package dev.onecontroll.phone.ui

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.VolumeOff
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.onecontroll.phone.net.BatterySamplePoint
import dev.onecontroll.phone.net.ChargeSessionRecord
import dev.onecontroll.phone.net.DiskStatItem
import dev.onecontroll.phone.net.NowPlayingInfo
import dev.onecontroll.phone.net.OneControllClient
import dev.onecontroll.phone.net.RemoteAiTracker
import dev.onecontroll.phone.net.SystemStats
import dev.onecontroll.phone.net.WirelessAlertSettings
import dev.onecontroll.phone.net.WirelessBattery
import dev.onecontroll.phone.theme.OneColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private data class AccentPreset(val id: String, val label: String, val color: Color)

private val StatsAccents = listOf(
    AccentPreset("teal", "Teal", Color(0xFF2DD4BF)),
    AccentPreset("cyan", "Cyan", Color(0xFF38BDF8)),
    AccentPreset("emerald", "Emerald", Color(0xFF34D399)),
    AccentPreset("amber", "Amber", Color(0xFFF59E0B)),
    AccentPreset("violet", "Violet", Color(0xFFA78BFA)),
    AccentPreset("rose", "Rose", Color(0xFFFB7185)),
)

private data class AiCreditTracker(
    val id: String,
    val name: String,
    val remaining: Float,
    val total: Float,
    val unit: String,
)

private data class CustomProgressGoal(
    val id: String,
    val title: String,
    val current: Float,
    val target: Float,
    val unit: String,
)

private val DefaultWidgetOrder = listOf(
    "clock",
    "now_playing",
    "ai_credits",
    "wireless_charges",
    "custom_progress",
    "cpu",
    "gpu",
    "ram",
    "vram",
    "network",
    "disks",
    "temps",
    "focus",
)

private fun widgetDisplayName(id: String): String = when (id) {
    "clock" -> "Desk Clock & Uptime"
    "now_playing" -> "PC Now Playing"
    "ai_credits" -> "AI Credits & Tokens"
    "wireless_charges" -> "Wireless Charges"
    "custom_progress" -> "Progress Trackers"
    "cpu" -> "CPU Load"
    "gpu" -> "GPU Load"
    "ram" -> "RAM Memory"
    "vram" -> "GPU VRAM"
    "network" -> "Network Speed"
    "disks" -> "Storage Disks"
    "temps" -> "Temperatures"
    "focus" -> "Focus Timer"
    else -> id
}

private fun loadColorForPercent(pct: Float, accent: Color): Color = when {
    pct >= 85f -> OneColors.Danger
    pct >= 68f -> OneColors.Warning
    else -> accent
}

private fun remainingColorForPercent(remainingPct: Float, accent: Color): Color = when {
    remainingPct <= 12f -> OneColors.Danger
    remainingPct <= 28f -> OneColors.Warning
    else -> accent
}

private fun tempColor(tempC: Float, accent: Color): Color = when {
    tempC >= 82f -> OneColors.Danger
    tempC >= 70f -> OneColors.Warning
    else -> accent
}

private fun formatSpeed(kbps: Float): String = when {
    kbps >= 1024f -> String.format("%.2f MB/s", kbps / 1024f)
    kbps >= 10f -> String.format("%.0f KB/s", kbps)
    else -> String.format("%.1f KB/s", kbps)
}

private fun formatCompactNum(v: Float): String {
    return when {
        v >= 1_000_000f -> String.format("%.2fM", v / 1_000_000f)
        v >= 10_000f -> String.format("%.1fk", v / 1_000f)
        v % 1f == 0f -> v.toInt().toString()
        else -> String.format("%.2f", v)
    }
}

private fun loadAiTrackers(raw: String?): List<AiCreditTracker> {
    if (raw.isNullOrBlank()) {
        return listOf(
            AiCreditTracker("ai-1", "AI Credits", 750f, 1000f, "credits"),
            AiCreditTracker("ai-2", "Token Quota", 420f, 500f, "k tok"),
        )
    }
    return runCatching {
        val arr = JSONArray(raw)
        List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            AiCreditTracker(
                id = o.optString("id", "ai-$i"),
                name = o.optString("name", "AI Credits"),
                remaining = o.optDouble("remaining", 0.0).toFloat(),
                total = o.optDouble("total", 100.0).toFloat().coerceAtLeast(1f),
                unit = o.optString("unit", "credits"),
            )
        }
    }.getOrDefault(emptyList())
}

private fun serializeAiTrackers(list: List<AiCreditTracker>): String {
    val arr = JSONArray()
    list.forEach { t ->
        arr.put(
            JSONObject()
                .put("id", t.id)
                .put("name", t.name)
                .put("remaining", t.remaining.toDouble())
                .put("total", t.total.toDouble())
                .put("unit", t.unit)
        )
    }
    return arr.toString()
}

private fun loadProgressGoals(raw: String?): List<CustomProgressGoal> {
    if (raw.isNullOrBlank()) {
        return listOf(
            CustomProgressGoal("goal-1", "Daily Tasks", 4f, 10f, "done"),
        )
    }
    return runCatching {
        val arr = JSONArray(raw)
        List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            CustomProgressGoal(
                id = o.optString("id", "goal-$i"),
                title = o.optString("title", "Progress"),
                current = o.optDouble("current", 0.0).toFloat(),
                target = o.optDouble("target", 100.0).toFloat().coerceAtLeast(1f),
                unit = o.optString("unit", "%"),
            )
        }
    }.getOrDefault(emptyList())
}

private fun serializeProgressGoals(list: List<CustomProgressGoal>): String {
    val arr = JSONArray()
    list.forEach { g ->
        arr.put(
            JSONObject()
                .put("id", g.id)
                .put("title", g.title)
                .put("current", g.current.toDouble())
                .put("target", g.target.toDouble())
                .put("unit", g.unit)
        )
    }
    return arr.toString()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StatsScreen(
    client: OneControllClient,
    fullscreen: Boolean,
    onToggleFullscreen: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("onecontroll_stats_prefs", Context.MODE_PRIVATE) }
    val connected by client.connected.collectAsState()
    val stats by client.systemStats.collectAsState()
    val remoteAiTrackers by client.remoteAiTrackers.collectAsState()

    var showCustomizeSheet by remember { mutableStateOf(false) }

    // Appearance & layout preferences
    var accentId by remember { mutableStateOf(prefs.getString("accent_id", "teal") ?: "teal") }
    var useRingStyle by remember { mutableStateOf(prefs.getBoolean("use_ring_style", false)) }
    var compactMode by remember { mutableStateOf(prefs.getBoolean("compact_mode", false)) }
    var intervalMs by remember { mutableLongStateOf(prefs.getLong("interval_ms", 1000L)) }
    var selectedDiskMount by remember { mutableStateOf(prefs.getString("selected_disk", "") ?: "") }
    var diskMenuExpanded by remember { mutableStateOf(false) }

    // Visibility map for all widgets
    var visibleMap by remember {
        mutableStateOf(
            mapOf(
                "clock" to prefs.getBoolean("show_clock", true),
                "now_playing" to prefs.getBoolean("show_now_playing", true),
                "ai_credits" to prefs.getBoolean("show_ai_credits", true),
                "wireless_charges" to prefs.getBoolean("show_wireless_charges", true),
                "custom_progress" to prefs.getBoolean("show_custom_progress", true),
                "cpu" to prefs.getBoolean("show_cpu", true),
                "ram" to prefs.getBoolean("show_ram", true),
                "gpu" to prefs.getBoolean("show_gpu", true),
                "vram" to prefs.getBoolean("show_vram", true),
                "network" to prefs.getBoolean("show_net", true),
                "disks" to prefs.getBoolean("show_disk", true),
                "temps" to prefs.getBoolean("show_temp", true),
                "focus" to prefs.getBoolean("show_focus", false),
            )
        )
    }

    // Customizable widget ordering
    var widgetOrder by remember {
        val saved = prefs.getString("widget_order", null)?.split(",")?.filter { it in DefaultWidgetOrder }
        val merged = if (!saved.isNullOrEmpty()) {
            saved + DefaultWidgetOrder.filterNot { it in saved }
        } else {
            DefaultWidgetOrder
        }
        mutableStateOf(merged)
    }

    // Live-sync when settings are changed from the top-right Settings menu
    DisposableEffect(prefs) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { p, _ ->
            accentId = p.getString("accent_id", "teal") ?: "teal"
            useRingStyle = p.getBoolean("use_ring_style", false)
            compactMode = p.getBoolean("compact_mode", false)
            intervalMs = p.getLong("interval_ms", 1000L)
            visibleMap = mapOf(
                "clock" to p.getBoolean("show_clock", true),
                "now_playing" to p.getBoolean("show_now_playing", true),
                "ai_credits" to p.getBoolean("show_ai_credits", true),
                "wireless_charges" to p.getBoolean("show_wireless_charges", true),
                "custom_progress" to p.getBoolean("show_custom_progress", true),
                "cpu" to p.getBoolean("show_cpu", true),
                "ram" to p.getBoolean("show_ram", true),
                "gpu" to p.getBoolean("show_gpu", true),
                "vram" to p.getBoolean("show_vram", true),
                "network" to p.getBoolean("show_net", true),
                "disks" to p.getBoolean("show_disk", true),
                "temps" to p.getBoolean("show_temp", true),
                "focus" to p.getBoolean("show_focus", false),
            )
            val saved = p.getString("widget_order", null)?.split(",")?.filter { it in DefaultWidgetOrder }
            if (!saved.isNullOrEmpty()) {
                widgetOrder = saved + DefaultWidgetOrder.filterNot { it in saved }
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    // AI Credits & Custom Progress Trackers
    var aiTrackers by remember { mutableStateOf(loadAiTrackers(prefs.getString("ai_trackers_json", null))) }
    var progressGoals by remember { mutableStateOf(loadProgressGoals(prefs.getString("progress_goals_json", null))) }

    // Edit/Add Dialog states
    var editingAi by remember { mutableStateOf<AiCreditTracker?>(null) }
    var showAddAiDialog by remember { mutableStateOf(false) }
    var editingGoal by remember { mutableStateOf<CustomProgressGoal?>(null) }
    var showAddGoalDialog by remember { mutableStateOf(false) }

    // Focus Timer state
    var focusDurationSec by remember { mutableIntStateOf(25 * 60) }
    var focusRemainingSec by remember { mutableIntStateOf(25 * 60) }
    var focusRunning by remember { mutableStateOf(false) }

    // Live Desk Clock & Session Uptime
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var connectedSinceMs by remember { mutableLongStateOf(if (connected) System.currentTimeMillis() else 0L) }

    LaunchedEffect(connected) {
        connectedSinceMs = if (connected) System.currentTimeMillis() else 0L
    }

    LaunchedEffect(Unit) {
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(1000L)
        }
    }

    LaunchedEffect(focusRunning) {
        while (focusRunning && focusRemainingSec > 0) {
            delay(1000L)
            if (focusRunning && focusRemainingSec > 0) {
                focusRemainingSec -= 1
            }
            if (focusRemainingSec == 0) {
                focusRunning = false
            }
        }
    }

    val accentColor = OneColors.Accent

    fun toggleWidget(id: String) {
        val next = !(visibleMap[id] ?: true)
        visibleMap = visibleMap.toMutableMap().apply { put(id, next) }
        val key = when (id) {
            "network" -> "show_net"
            "disks" -> "show_disk"
            "temps" -> "show_temp"
            else -> "show_$id"
        }
        prefs.edit().putBoolean(key, next).apply()
    }

    fun moveWidget(id: String, delta: Int) {
        val idx = widgetOrder.indexOf(id)
        val target = idx + delta
        if (idx < 0 || target !in widgetOrder.indices) return
        val mutable = widgetOrder.toMutableList()
        val item = mutable.removeAt(idx)
        mutable.add(target, item)
        widgetOrder = mutable
        prefs.edit().putString("widget_order", mutable.joinToString(",")).apply()
    }

    fun saveAiList(updated: List<AiCreditTracker>) {
        aiTrackers = updated
        prefs.edit().putString("ai_trackers_json", serializeAiTrackers(updated)).apply()
    }

    fun saveGoalList(updated: List<CustomProgressGoal>) {
        progressGoals = updated
        prefs.edit().putString("progress_goals_json", serializeProgressGoals(updated)).apply()
    }

    val activeDisk: DiskStatItem? = remember(stats.disks, selectedDiskMount) {
        stats.disks.find { it.mount == selectedDiskMount } ?: stats.disks.firstOrNull()
    }

    LaunchedEffect(connected, intervalMs) {
        if (connected) {
            client.setStatsStream(true, intervalMs)
            client.requestAiTrackers()
        }
    }

    BackHandler(enabled = fullscreen) {
        onToggleFullscreen(false)
    }

    // Horizontal Landscape Dock Mode: lock landscape, keep screen awake, hide system bars
    DisposableEffect(fullscreen) {
        val activity = context as? Activity
        if (fullscreen && activity != null) {
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        }
        onDispose {
            if (fullscreen && activity != null) {
                activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
                controller.show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    if (fullscreen) {
        LandscapeDockView(
            client = client,
            stats = stats,
            activeDisk = activeDisk,
            connected = connected,
            accent = accentColor,
            nowMs = nowMs,
            visibleMap = visibleMap,
            remoteAiTrackers = remoteAiTrackers,
            aiTrackers = aiTrackers,
            progressGoals = progressGoals,
            onMediaAction = { client.mediaControl(it) },
            onSwitchAudioOutput = { client.switchAudioOutput() },
            onExitFullscreen = { onToggleFullscreen(false) }
        )
        return
    }

    val cardSpacing = if (compactMode) 8.dp else 12.dp

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(cardSpacing)
    ) {
        // Compact Telemetry Header (44dp touch targets)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text("Stats", fontSize = 21.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(if (connected) OneColors.Success else OneColors.Warning)
                    )
                    Text(
                        if (connected) "Live · ${intervalMs / 1000.0}s" else "Offline · Local widgets",
                        fontSize = 12.sp,
                        color = OneColors.TextSecondary
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                // Quick view-style toggle (Bars <-> Rings); full customization lives in Settings
                FilledTonalIconButton(
                    onClick = {
                        val next = !useRingStyle
                        useRingStyle = next
                        prefs.edit().putBoolean("use_ring_style", next).apply()
                    },
                    modifier = Modifier.size(44.dp),
                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = OneColors.SurfaceHigh,
                        contentColor = accentColor
                    )
                ) {
                    Icon(
                        if (useRingStyle) Icons.Outlined.ViewAgenda else Icons.Outlined.DonutLarge,
                        contentDescription = "Toggle Bars / Rings",
                        modifier = Modifier.size(20.dp)
                    )
                }
                Button(
                    onClick = { onToggleFullscreen(true) },
                    shape = CircleShape,
                    contentPadding = PaddingValues(horizontal = 15.dp, vertical = 0.dp),
                    modifier = Modifier.height(44.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = accentColor, contentColor = OneColors.TextOnAccent)
                ) {
                    Icon(Icons.Outlined.Fullscreen, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("Dock", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }

        // Core Hardware Vitals (CPU, GPU, RAM, VRAM) rendered as a cohesive 2x2 Matrix in BOTH Bar and Ring styles
        val hardwareIds = setOf("cpu", "gpu", "ram", "vram")
        var hardwareRendered = false

        widgetOrder.forEach { id ->
            if (visibleMap[id] != true) return@forEach

            if (id in hardwareIds) {
                if (!hardwareRendered) {
                    hardwareRendered = true
                    val enabledHw = widgetOrder.filter { it in hardwareIds && visibleMap[it] == true }
                    val hwMetrics = enabledHw.map { rid ->
                        when (rid) {
                            "cpu" -> PieMetric(
                                label = "CPU",
                                percent = stats.cpuPercent,
                                sublabel = stats.cpuTempC?.let { "${it.toInt()}°C" } ?: stats.cpuName.replace("(R)", "").replace("(TM)", "").trim()
                            )
                            "gpu" -> PieMetric(
                                label = "GPU",
                                percent = stats.gpuPercent,
                                sublabel = stats.gpuTempC?.let { "${it.toInt()}°C" } ?: stats.gpuName
                            )
                            "ram" -> PieMetric(
                                label = "RAM",
                                percent = stats.ramPercent,
                                sublabel = String.format(Locale.US, "%.1f / %.0f GB", stats.ramUsedGb, stats.ramTotalGb)
                            )
                            else -> PieMetric(
                                label = "VRAM",
                                percent = stats.vramPercent,
                                sublabel = "${stats.vramUsedMb} / ${stats.vramTotalMb} MB"
                            )
                        }
                    }
                    hwMetrics.chunked(2).forEach { rowItems ->
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            rowItems.forEach { item ->
                                if (useRingStyle) {
                                    PieChartTile(
                                        metric = item,
                                        accent = accentColor,
                                        ringSize = if (compactMode) 76.dp else 88.dp,
                                        strokeWidth = 9.dp,
                                        valueFontSize = 18,
                                        modifier = Modifier.weight(1f)
                                    )
                                } else {
                                    HardwareBarTile(
                                        metric = item,
                                        accent = accentColor,
                                        compact = compactMode,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                            if (rowItems.size == 1) {
                                Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }
                return@forEach
            }

            when (id) {
                "clock" -> DeskClockCard(
                    nowMs = nowMs,
                    connected = connected,
                    connectedSinceMs = connectedSinceMs,
                    accent = accentColor,
                    compact = compactMode
                )
                "now_playing" -> NowPlayingCard(
                    nowPlaying = stats.nowPlaying,
                    connected = connected,
                    accent = accentColor,
                    compact = compactMode,
                    onMediaAction = { client.mediaControl(it) }
                )
                "ai_credits" -> AiCreditsCard(
                    remoteTrackers = remoteAiTrackers,
                    manualTrackers = aiTrackers,
                    connected = connected,
                    nowMs = nowMs,
                    accent = accentColor,
                    compact = compactMode,
                    onRefresh = { client.refreshAiTrackers() },
                    onAdd = { showAddAiDialog = true },
                    onEditManual = { editingAi = it },
                    onDeleteManual = { tracker ->
                        saveAiList(aiTrackers.filterNot { it.id == tracker.id })
                    },
                    onDeleteRemote = { client.deleteAiTracker(it.id) },
                    onAdjustManual = { tracker, delta ->
                        saveAiList(
                            aiTrackers.map {
                                if (it.id == tracker.id) {
                                    it.copy(remaining = (it.remaining + delta).coerceIn(0f, it.total))
                                } else it
                            }
                        )
                    }
                )
                "wireless_charges" -> WirelessChargesCard(
                    devices = stats.wirelessBatteries,
                    alertSettings = stats.wirelessAlertSettings,
                    backendLabel = stats.wirelessBackend,
                    connected = connected,
                    accent = accentColor,
                    compact = compactMode,
                    prefs = prefs,
                    onRefresh = { client.refreshWirelessBatteries() },
                    onSetDevicePref = { key, alias, hidden, thresh ->
                        client.setWirelessDevicePref(key, alias, hidden, thresh)
                    },
                    onSetAlertSettings = { defThresh, warn105, notifyFull ->
                        client.setWirelessAlertSettings(defThresh, warn105, notifyFull)
                    },
                    onClearHistory = { key -> client.clearWirelessHistory(key) }
                )
                "custom_progress" -> CustomProgressCard(
                    goals = progressGoals,
                    accent = accentColor,
                    compact = compactMode,
                    onAdd = { showAddGoalDialog = true },
                    onEdit = { editingGoal = it },
                    onIncrement = { goal, delta ->
                        saveGoalList(
                            progressGoals.map {
                                if (it.id == goal.id) {
                                    it.copy(current = (it.current + delta).coerceIn(0f, it.target))
                                } else it
                            }
                        )
                    }
                )
                "cpu" -> MetricBarCard(
                    title = "CPU",
                    subtitle = stats.cpuName,
                    valueLabel = "${stats.cpuPercent.toInt()}%",
                    detail = stats.cpuTempC?.let { "${it.toInt()}°C" } ?: "",
                    percent = stats.cpuPercent,
                    accent = accentColor,
                    compact = compactMode
                )
                "ram" -> MetricBarCard(
                    title = "RAM Memory",
                    subtitle = String.format("%.1f / %.1f GB", stats.ramUsedGb, stats.ramTotalGb),
                    valueLabel = "${stats.ramPercent.toInt()}%",
                    detail = "",
                    percent = stats.ramPercent,
                    accent = accentColor,
                    compact = compactMode
                )
                "gpu" -> MetricBarCard(
                    title = "GPU",
                    subtitle = stats.gpuName,
                    valueLabel = "${stats.gpuPercent.toInt()}%",
                    detail = stats.gpuTempC?.let { "${it.toInt()}°C" } ?: "",
                    percent = stats.gpuPercent,
                    accent = accentColor,
                    compact = compactMode
                )
                "vram" -> MetricBarCard(
                    title = "GPU VRAM",
                    subtitle = "${stats.vramUsedMb} / ${stats.vramTotalMb} MB",
                    valueLabel = "${stats.vramPercent.toInt()}%",
                    detail = "",
                    percent = stats.vramPercent,
                    accent = accentColor,
                    compact = compactMode
                )
                "network" -> NetworkSpeedCard(stats.netDownKbps, stats.netUpKbps, accentColor, compactMode)
                "disks" -> StorageDisksCard(
                    stats = stats,
                    activeDisk = activeDisk,
                    accent = accentColor,
                    diskMenuExpanded = diskMenuExpanded,
                    onExpandChange = { diskMenuExpanded = it },
                    onSelectDisk = { mount ->
                        selectedDiskMount = mount
                        prefs.edit().putString("selected_disk", mount).apply()
                    }
                )
                "temps" -> TemperaturesCard(stats.cpuTempC, stats.gpuTempC, accentColor)
                "focus" -> FocusTimerCard(
                    durationSec = focusDurationSec,
                    remainingSec = focusRemainingSec,
                    running = focusRunning,
                    accent = accentColor,
                    onToggleRun = { focusRunning = !focusRunning },
                    onReset = {
                        focusRunning = false
                        focusRemainingSec = focusDurationSec
                    },
                    onSelectPreset = { minutes ->
                        focusRunning = false
                        focusDurationSec = minutes * 60
                        focusRemainingSec = minutes * 60
                    }
                )
            }
        }
    }

    // Full Customization Bottom Sheet (Accent, Style, Density, Refresh Rate, Visibility & Order)
    if (showCustomizeSheet) {
        ModalBottomSheet(
            onDismissRequest = { showCustomizeSheet = false },
            containerColor = OneColors.Surface,
            contentColor = OneColors.TextPrimary,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 28.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Text("Customize Stats", fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)

                // Accent Color Picker
                Text("Accent Color", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = OneColors.TextSecondary)
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                ) {
                    StatsAccents.forEach { preset ->
                        val selected = accentId == preset.id
                        Surface(
                            onClick = {
                                accentId = preset.id
                                prefs.edit().putString("accent_id", preset.id).apply()
                            },
                            shape = CircleShape,
                            color = if (selected) preset.color.copy(alpha = 0.2f) else OneColors.Canvas,
                            border = BorderStroke(if (selected) 2.dp else 1.dp, if (selected) preset.color else OneColors.BorderSubtle),
                            modifier = Modifier.height(44.dp)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(7.dp)
                            ) {
                                Box(modifier = Modifier.size(12.dp).clip(CircleShape).background(preset.color))
                                Text(preset.label, fontSize = 12.5.sp, color = OneColors.TextPrimary)
                            }
                        }
                    }
                }

                // Style & Density
                Text("Layout & Style", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = OneColors.TextSecondary)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    FilterChip(
                        selected = !useRingStyle,
                        onClick = {
                            useRingStyle = false
                            prefs.edit().putBoolean("use_ring_style", false).apply()
                        },
                        label = { Text("Bars") }
                    )
                    FilterChip(
                        selected = useRingStyle,
                        onClick = {
                            useRingStyle = true
                            prefs.edit().putBoolean("use_ring_style", true).apply()
                        },
                        label = { Text("Rings") }
                    )
                    Spacer(Modifier.weight(1f))
                    FilterChip(
                        selected = compactMode,
                        onClick = {
                            compactMode = !compactMode
                            prefs.edit().putBoolean("compact_mode", compactMode).apply()
                        },
                        label = { Text(if (compactMode) "Compact" else "Comfortable") }
                    )
                }

                // Refresh Rate
                Text("Telemetry Refresh", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = OneColors.TextSecondary)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(500L to "0.5s", 1000L to "1.0s", 2000L to "2.0s").forEach { (ms, label) ->
                        FilterChip(
                            selected = intervalMs == ms,
                            onClick = {
                                intervalMs = ms
                                prefs.edit().putLong("interval_ms", ms).apply()
                            },
                            label = { Text(label) }
                        )
                    }
                }

                HorizontalDivider(color = OneColors.BorderSubtle)

                // Reorderable Widget Visibility List
                Text("Widgets & Order", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = OneColors.TextSecondary)
                widgetOrder.forEachIndexed { idx, id ->
                    val enabled = visibleMap[id] == true
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(OneColors.Canvas)
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Switch(
                            checked = enabled,
                            onCheckedChange = { toggleWidget(id) },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = OneColors.TextOnAccent,
                                checkedTrackColor = accentColor
                            )
                        )
                        Text(
                            text = widgetDisplayName(id),
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = if (enabled) OneColors.TextPrimary else OneColors.TextMuted,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(
                            onClick = { moveWidget(id, -1) },
                            enabled = idx > 0,
                            modifier = Modifier.size(40.dp)
                        ) {
                            Icon(Icons.Outlined.KeyboardArrowUp, contentDescription = "Move Up", tint = if (idx > 0) OneColors.TextSecondary else OneColors.BorderSubtle)
                        }
                        IconButton(
                            onClick = { moveWidget(id, 1) },
                            enabled = idx < widgetOrder.lastIndex,
                            modifier = Modifier.size(40.dp)
                        ) {
                            Icon(Icons.Outlined.KeyboardArrowDown, contentDescription = "Move Down", tint = if (idx < widgetOrder.lastIndex) OneColors.TextSecondary else OneColors.BorderSubtle)
                        }
                    }
                }
            }
        }
    }

    // Add / Edit AI Credit Tracker Dialog (supports Manual + PC Auto-Sync providers)
    if (showAddAiDialog || editingAi != null) {
        AiTrackerDialog(
            initial = editingAi,
            connected = connected,
            accent = accentColor,
            onDismiss = {
                showAddAiDialog = false
                editingAi = null
            },
            onSaveManual = { saved ->
                val exists = aiTrackers.any { it.id == saved.id }
                val updated = if (exists) aiTrackers.map { if (it.id == saved.id) saved else it } else aiTrackers + saved
                saveAiList(updated)
                showAddAiDialog = false
                editingAi = null
            },
            onSaveRemote = { id, name, provider, apiKey, endpointUrl, remPath, totPath, budget, unit ->
                client.upsertAiTracker(
                    id = id,
                    name = name,
                    provider = provider,
                    apiKey = apiKey,
                    endpointUrl = endpointUrl,
                    remainingPath = remPath,
                    totalPath = totPath,
                    totalBudget = budget,
                    unit = unit,
                )
                showAddAiDialog = false
                editingAi = null
            },
            onDelete = editingAi?.let { target ->
                {
                    saveAiList(aiTrackers.filterNot { it.id == target.id })
                    editingAi = null
                }
            }
        )
    }

    // Add / Edit Custom Progress Goal Dialog
    if (showAddGoalDialog || editingGoal != null) {
        ProgressGoalDialog(
            initial = editingGoal,
            accent = accentColor,
            onDismiss = {
                showAddGoalDialog = false
                editingGoal = null
            },
            onSave = { saved ->
                val exists = progressGoals.any { it.id == saved.id }
                val updated = if (exists) progressGoals.map { if (it.id == saved.id) saved else it } else progressGoals + saved
                saveGoalList(updated)
                showAddGoalDialog = false
                editingGoal = null
            },
            onDelete = editingGoal?.let { target ->
                {
                    saveGoalList(progressGoals.filterNot { it.id == target.id })
                    editingGoal = null
                }
            }
        )
    }
}

@Composable
private fun DeskClockCard(
    nowMs: Long,
    connected: Boolean,
    connectedSinceMs: Long,
    accent: Color,
    compact: Boolean,
) {
    val timeStr = remember(nowMs / 1000L) {
        SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(nowMs))
    }
    val dateStr = remember(nowMs / 60_000L) {
        SimpleDateFormat("EEE, MMM d", Locale.getDefault()).format(Date(nowMs))
    }
    val uptimeStr = if (connected && connectedSinceMs > 0L) {
        val sec = ((nowMs - connectedSinceMs) / 1000L).coerceAtLeast(0L)
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        if (h > 0) String.format("%dh %02dm", h, m) else String.format("%02d:%02d", m, s)
    } else "Offline"

    TonalCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = timeStr,
                    fontSize = if (compact) 24.sp else 30.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    color = OneColors.TextPrimary
                )
                Text(dateStr, fontSize = 12.5.sp, color = OneColors.TextSecondary)
            }
            Column(horizontalAlignment = Alignment.End) {
                Text("Session", fontSize = 11.5.sp, color = OneColors.TextMuted)
                Text(
                    text = uptimeStr,
                    fontSize = 15.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    color = if (connected) accent else OneColors.TextMuted
                )
            }
        }
    }
}

@Composable
private fun AiCreditsCard(
    remoteTrackers: List<RemoteAiTracker>,
    manualTrackers: List<AiCreditTracker>,
    connected: Boolean,
    nowMs: Long,
    accent: Color,
    compact: Boolean,
    onRefresh: () -> Unit,
    onAdd: () -> Unit,
    onEditManual: (AiCreditTracker) -> Unit,
    onDeleteManual: (AiCreditTracker) -> Unit,
    onDeleteRemote: (RemoteAiTracker) -> Unit,
    onAdjustManual: (AiCreditTracker, Float) -> Unit,
) {
    TonalCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("AI Credits & Tokens", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                if (connected) {
                    IconButton(onClick = onRefresh, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Outlined.Refresh, contentDescription = "Refresh AI trackers", tint = accent, modifier = Modifier.size(18.dp))
                    }
                }
                FilledTonalButton(
                    onClick = onAdd,
                    shape = CircleShape,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                    modifier = Modifier.height(36.dp)
                ) {
                    Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Add", fontSize = 12.sp)
                }
            }
        }

        if (remoteTrackers.isEmpty() && manualTrackers.isEmpty()) {
            Text(
                "Tap Refresh to auto-detect local AI tools (Antigravity, Claude Code, Codex, Command Code, WorkBuddy, Grok, Cline, CodexBar) or tap Add to enter an API key (OpenRouter, Ollama, Z.ai, MiniMax, Mistral Vibe, DeepSeek, etc.).",
                fontSize = 12.5.sp,
                color = OneColors.TextMuted
            )
        } else {
            var itemIndex = 0
            // 1. Live PC Auto-Synced Trackers
            remoteTrackers.forEach { rt ->
                if (itemIndex++ > 0) HorizontalDivider(color = OneColors.BorderSubtle)
                val pct = ((rt.remaining / rt.total) * 100f).coerceIn(0f, 100f)
                val animPct by animateFloatAsState(pct / 100f, tween(250), label = rt.id)
                val barColor = if (rt.error != null) OneColors.Danger else remainingColorForPercent(pct, accent)
                val agoStr = if (rt.updatedAtMs > 0L) {
                    val secs = ((nowMs - rt.updatedAtMs) / 1000L).coerceAtLeast(0L)
                    if (secs < 60) "${secs}s ago" else "${secs / 60}m ago"
                } else ""

                Column(verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f).padding(end = 8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = rt.name,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = OneColors.TextPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                val isAuto = rt.id.startsWith("auto:")
                                Surface(
                                    shape = CircleShape,
                                    color = if (rt.error != null) OneColors.DangerBg else accent.copy(alpha = 0.16f),
                                    border = BorderStroke(1.dp, if (rt.error != null) OneColors.DangerBorder else accent.copy(alpha = 0.45f))
                                ) {
                                    Text(
                                        text = if (rt.error != null) "Error" else if (isAuto) "Auto" else "Live",
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (rt.error != null) OneColors.Danger else accent,
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                                    )
                                }
                            }
                            Text(
                                text = rt.error ?: "${formatCompactNum(rt.remaining)} / ${formatCompactNum(rt.total)} ${rt.unit} · ${rt.status}${if (agoStr.isNotEmpty()) " ($agoStr)" else ""}",
                                fontSize = 11.5.sp,
                                fontFamily = FontFamily.Monospace,
                                color = if (rt.error != null) OneColors.Danger else OneColors.TextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = if (rt.error != null) "—" else "${pct.toInt()}%",
                                fontSize = 14.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                color = barColor
                            )
                            if (!rt.id.startsWith("auto:")) {
                                IconButton(onClick = { onDeleteRemote(rt) }, modifier = Modifier.size(34.dp)) {
                                    Icon(Icons.Outlined.Close, contentDescription = "Remove tracker", tint = OneColors.TextMuted, modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }
                    LinearProgressIndicator(
                        progress = { if (rt.error != null) 0f else animPct },
                        modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape),
                        color = barColor,
                        trackColor = OneColors.Canvas,
                        strokeCap = StrokeCap.Round,
                        gapSize = 0.dp,
                        drawStopIndicator = {}
                    )
                }
            }

            // 2. Local Manual Trackers
            manualTrackers.forEach { tracker ->
                if (itemIndex++ > 0) HorizontalDivider(color = OneColors.BorderSubtle)
                val pct = ((tracker.remaining / tracker.total) * 100f).coerceIn(0f, 100f)
                val animPct by animateFloatAsState(pct / 100f, tween(250), label = tracker.id)
                val barColor = remainingColorForPercent(pct, accent)
                val step = (tracker.total * 0.05f).coerceAtLeast(1f).roundToInt().toFloat()

                Column(
                    verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 6.dp),
                    modifier = Modifier.fillMaxWidth().clickable { onEditManual(tracker) }
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f).padding(end = 6.dp)) {
                            Text(tracker.name, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = OneColors.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                "${formatCompactNum(tracker.remaining)} / ${formatCompactNum(tracker.total)} ${tracker.unit} left",
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                color = OneColors.TextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            IconButton(onClick = { onAdjustManual(tracker, -step) }, modifier = Modifier.size(34.dp)) {
                                Icon(Icons.Outlined.Remove, contentDescription = "Decrease", tint = OneColors.TextSecondary, modifier = Modifier.size(16.dp))
                            }
                            Text(
                                "${pct.toInt()}%",
                                fontSize = 14.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                color = barColor
                            )
                            IconButton(onClick = { onAdjustManual(tracker, step) }, modifier = Modifier.size(34.dp)) {
                                Icon(Icons.Outlined.Add, contentDescription = "Increase", tint = accent, modifier = Modifier.size(16.dp))
                            }
                            IconButton(onClick = { onDeleteManual(tracker) }, modifier = Modifier.size(34.dp)) {
                                Icon(Icons.Outlined.Close, contentDescription = "Remove tracker", tint = OneColors.TextMuted, modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                    LinearProgressIndicator(
                        progress = { animPct },
                        modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape),
                        color = barColor,
                        trackColor = OneColors.Canvas,
                        strokeCap = StrokeCap.Round,
                        gapSize = 0.dp,
                        drawStopIndicator = {}
                    )
                }
            }
        }
    }
}

@Composable
private fun CustomProgressCard(
    goals: List<CustomProgressGoal>,
    accent: Color,
    compact: Boolean,
    onAdd: () -> Unit,
    onEdit: (CustomProgressGoal) -> Unit,
    onIncrement: (CustomProgressGoal, Float) -> Unit,
) {
    TonalCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Progress Trackers", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
            FilledTonalButton(
                onClick = onAdd,
                shape = CircleShape,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                modifier = Modifier.height(36.dp)
            ) {
                Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Add", fontSize = 12.sp)
            }
        }

        if (goals.isEmpty()) {
            Text("Track tasks, render milestones, or daily goals with custom progress bars.", fontSize = 12.5.sp, color = OneColors.TextMuted)
        } else {
            goals.forEachIndexed { idx, goal ->
                if (idx > 0) HorizontalDivider(color = OneColors.BorderSubtle)
                val pct = ((goal.current / goal.target) * 100f).coerceIn(0f, 100f)
                val animPct by animateFloatAsState(pct / 100f, tween(250), label = goal.id)
                val done = pct >= 100f
                val barColor = if (done) OneColors.Success else accent

                Column(
                    verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 6.dp),
                    modifier = Modifier.fillMaxWidth().clickable { onEdit(goal) }
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(goal.title, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = OneColors.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                "${formatCompactNum(goal.current)} / ${formatCompactNum(goal.target)} ${goal.unit}",
                                fontSize = 12.sp,
                                fontFamily = FontFamily.Monospace,
                                color = OneColors.TextSecondary
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            IconButton(onClick = { onIncrement(goal, -1f) }, modifier = Modifier.size(36.dp)) {
                                Icon(Icons.Outlined.Remove, contentDescription = "Minus 1", tint = OneColors.TextSecondary, modifier = Modifier.size(16.dp))
                            }
                            Text(
                                "${pct.toInt()}%",
                                fontSize = 14.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                color = barColor
                            )
                            IconButton(onClick = { onIncrement(goal, 1f) }, modifier = Modifier.size(36.dp)) {
                                Icon(Icons.Outlined.Add, contentDescription = "Plus 1", tint = barColor, modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                    LinearProgressIndicator(
                        progress = { animPct },
                        modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape),
                        color = barColor,
                        trackColor = OneColors.Canvas,
                        strokeCap = StrokeCap.Round,
                        gapSize = 0.dp,
                        drawStopIndicator = {}
                    )
                }
            }
        }
    }
}

@Composable
private fun FocusTimerCard(
    durationSec: Int,
    remainingSec: Int,
    running: Boolean,
    accent: Color,
    onToggleRun: () -> Unit,
    onReset: () -> Unit,
    onSelectPreset: (Int) -> Unit,
) {
    val pct = if (durationSec > 0) (1f - remainingSec.toFloat() / durationSec.toFloat()).coerceIn(0f, 1f) else 0f
    val animPct by animateFloatAsState(pct, tween(250), label = "focus")
    val mins = remainingSec / 60
    val secs = remainingSec % 60

    TonalCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text("Focus Timer", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                Text(
                    String.format("%02d:%02d", mins, secs),
                    fontSize = 26.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    color = if (running) accent else OneColors.TextPrimary
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(
                    onClick = onReset,
                    shape = CircleShape,
                    modifier = Modifier.height(42.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp)
                ) { Text("Reset", fontSize = 12.sp) }
                Button(
                    onClick = onToggleRun,
                    shape = CircleShape,
                    modifier = Modifier.height(42.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (running) OneColors.DangerBg else accent,
                        contentColor = if (running) OneColors.Danger else OneColors.TextOnAccent
                    )
                ) { Text(if (running) "Pause" else "Start", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold) }
            }
        }
        LinearProgressIndicator(
            progress = { animPct },
            modifier = Modifier.fillMaxWidth().height(8.dp).clip(CircleShape),
            color = accent,
            trackColor = OneColors.Canvas,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(5 to "5m", 25 to "25m", 50 to "50m").forEach { (m, label) ->
                FilterChip(
                    selected = durationSec == m * 60,
                    onClick = { onSelectPreset(m) },
                    label = { Text(label, fontSize = 12.sp) }
                )
            }
        }
    }
}

@Composable
private fun AiTrackerDialog(
    initial: AiCreditTracker?,
    connected: Boolean,
    accent: Color,
    onDismiss: () -> Unit,
    onSaveManual: (AiCreditTracker) -> Unit,
    onSaveRemote: (
        id: String,
        name: String,
        provider: String,
        apiKey: String,
        endpointUrl: String,
        remainingPath: String,
        totalPath: String,
        budget: Float,
        unit: String,
    ) -> Unit,
    onDelete: (() -> Unit)?,
) {
    var autoSyncMode by remember { mutableStateOf(initial == null && connected) }
    var provider by remember { mutableStateOf("openrouter") }
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var apiKey by remember { mutableStateOf("") }
    var endpointUrl by remember { mutableStateOf("") }
    var remainingPath by remember { mutableStateOf("remaining") }
    var totalPath by remember { mutableStateOf("total") }
    var remaining by remember { mutableStateOf(initial?.remaining?.let { formatCompactNum(it) } ?: "100") }
    var total by remember { mutableStateOf(initial?.total?.let { formatCompactNum(it) } ?: "100") }
    var unit by remember { mutableStateOf(initial?.unit ?: "credits") }

    val providers = remember {
        listOf(
            "ollama" to "Ollama Cloud",
            "zai" to "Z.ai (GLM)",
            "minimax" to "MiniMax",
            "vibe" to "Mistral Vibe",
            "openrouter" to "OpenRouter",
            "deepseek" to "DeepSeek",
            "elevenlabs" to "ElevenLabs",
            "openai_admin" to "OpenAI Admin",
            "anthropic_admin" to "Anthropic Admin",
            "antigravity" to "Antigravity",
            "claude" to "Claude Code",
            "codex" to "Codex",
            "codexbar" to "CodexBar",
            "custom_json" to "Custom JSON",
            "local_cmd" to "Local File/Cmd",
            "webhook" to "Webhook Push",
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = OneColors.Surface,
        title = { Text(if (initial == null) "Add AI Tracker" else "Edit Manual Tracker", color = OneColors.TextPrimary) },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.verticalScroll(rememberScrollState())
            ) {
                if (initial == null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = autoSyncMode,
                            onClick = { autoSyncMode = true },
                            enabled = connected,
                            label = { Text("Auto-Sync (PC)") }
                        )
                        FilterChip(
                            selected = !autoSyncMode,
                            onClick = { autoSyncMode = false },
                            label = { Text("Manual") }
                        )
                    }
                }

                if (autoSyncMode) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.horizontalScroll(rememberScrollState())
                    ) {
                        providers.forEach { (id, label) ->
                            FilterChip(
                                selected = provider == id,
                                onClick = {
                                    provider = id
                                    if (name.isBlank()) name = label
                                },
                                label = { Text(label, fontSize = 12.sp) }
                            )
                        }
                    }

                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("Display Name") },
                        placeholder = { Text("e.g. OpenRouter, Claude Pro") },
                        singleLine = true
                    )

                    if (provider in setOf("ollama", "zai", "minimax", "vibe", "openrouter", "deepseek", "elevenlabs", "openai_admin", "anthropic_admin", "custom_json")) {
                        OutlinedTextField(
                            value = apiKey,
                            onValueChange = { apiKey = it },
                            label = {
                                Text(
                                    when (provider) {
                                        "openai_admin" -> "OpenAI Admin Key"
                                        "anthropic_admin" -> "Anthropic Admin Key"
                                        "custom_json" -> "Bearer Token (optional)"
                                        "ollama" -> "Ollama API Key (or OLLAMA_API_KEY env)"
                                        "zai" -> "Z.ai API Key (or ZAI_API_KEY env)"
                                        "minimax" -> "MiniMax Token Plan Key"
                                        "vibe" -> "Mistral API Key (optional)"
                                        else -> "API Key"
                                    }
                                )
                            },
                            singleLine = true
                        )
                    }

                    if (provider == "custom_json") {
                        OutlinedTextField(
                            value = endpointUrl,
                            onValueChange = { endpointUrl = it },
                            label = { Text("JSON Endpoint URL") },
                            placeholder = { Text("https://api.example.com/usage") },
                            singleLine = true
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = remainingPath,
                                onValueChange = { remainingPath = it },
                                label = { Text("Left Path") },
                                placeholder = { Text("data.remaining") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedTextField(
                                value = totalPath,
                                onValueChange = { totalPath = it },
                                label = { Text("Total Path") },
                                placeholder = { Text("data.total") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }

                    if (provider == "local_cmd") {
                        OutlinedTextField(
                            value = endpointUrl,
                            onValueChange = { endpointUrl = it },
                            label = { Text("JSON File Path or Shell Command") },
                            placeholder = { Text("C:\\path\\usage.json or python script.py") },
                            singleLine = true
                        )
                    }

                    if (provider == "webhook") {
                        Text(
                            "Push updates from any script or browser userscript on your PC via:\nPOST http://127.0.0.1:7878/api/ai-trackers\n{\"id\":\"...\",\"name\":\"Claude Pro\",\"remaining\":35,\"total\":45,\"unit\":\"msgs\"}",
                            fontSize = 11.5.sp,
                            fontFamily = FontFamily.Monospace,
                            color = OneColors.TextSecondary
                        )
                    }

                    if (provider in setOf("openai_admin", "anthropic_admin", "deepseek", "custom_json", "local_cmd", "webhook")) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = total,
                                onValueChange = { total = it },
                                label = { Text("Budget / Total") },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            OutlinedTextField(
                                value = unit,
                                onValueChange = { unit = it },
                                label = { Text("Unit") },
                                placeholder = { Text("$, msgs, tok") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                } else {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("Provider / Name") },
                        placeholder = { Text("e.g. Claude, OpenAI, Cursor") },
                        singleLine = true
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = remaining,
                            onValueChange = { remaining = it },
                            label = { Text("Left") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = total,
                            onValueChange = { total = it },
                            label = { Text("Total") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    OutlinedTextField(
                        value = unit,
                        onValueChange = { unit = it },
                        label = { Text("Unit") },
                        placeholder = { Text("credits, k tok, $, req") },
                        singleLine = true
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val tot = total.toFloatOrNull()?.coerceAtLeast(1f) ?: 100f
                    if (autoSyncMode) {
                        val slug = name.trim().lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifEmpty { provider }
                        onSaveRemote(
                            "$slug-${System.currentTimeMillis() % 10000}",
                            name.trim().ifEmpty { providers.find { it.first == provider }?.second ?: "AI Tracker" },
                            provider,
                            apiKey.trim(),
                            endpointUrl.trim(),
                            remainingPath.trim(),
                            totalPath.trim(),
                            tot,
                            unit.trim().ifEmpty { "$" },
                        )
                    } else {
                        val rem = remaining.toFloatOrNull()?.coerceIn(0f, tot) ?: 0f
                        onSaveManual(
                            AiCreditTracker(
                                id = initial?.id ?: "ai-${System.currentTimeMillis()}",
                                name = name.trim().ifEmpty { "AI Credits" },
                                remaining = rem,
                                total = tot,
                                unit = unit.trim().ifEmpty { "credits" },
                            )
                        )
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = OneColors.TextOnAccent)
            ) { Text("Save") }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (onDelete != null) {
                    TextButton(onClick = onDelete) { Text("Delete", color = OneColors.Danger) }
                }
                TextButton(onClick = onDismiss) { Text("Cancel", color = OneColors.TextSecondary) }
            }
        }
    )
}

@Composable
private fun ProgressGoalDialog(
    initial: CustomProgressGoal?,
    accent: Color,
    onDismiss: () -> Unit,
    onSave: (CustomProgressGoal) -> Unit,
    onDelete: (() -> Unit)?,
) {
    var title by remember { mutableStateOf(initial?.title ?: "") }
    var current by remember { mutableStateOf(initial?.current?.toInt()?.toString() ?: "0") }
    var target by remember { mutableStateOf(initial?.target?.toInt()?.toString() ?: "10") }
    var unit by remember { mutableStateOf(initial?.unit ?: "tasks") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = OneColors.Surface,
        title = { Text(if (initial == null) "Add Progress Bar" else "Edit Progress Bar", color = OneColors.TextPrimary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Label") },
                    placeholder = { Text("e.g. Render, Daily Tasks, Reading") },
                    singleLine = true
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = current,
                        onValueChange = { current = it },
                        label = { Text("Current") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = target,
                        onValueChange = { target = it },
                        label = { Text("Target") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }
                OutlinedTextField(
                    value = unit,
                    onValueChange = { unit = it },
                    label = { Text("Unit") },
                    placeholder = { Text("tasks, %, GB, pages") },
                    singleLine = true
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val tgt = target.toFloatOrNull()?.coerceAtLeast(1f) ?: 10f
                    val cur = current.toFloatOrNull()?.coerceIn(0f, tgt) ?: 0f
                    onSave(
                        CustomProgressGoal(
                            id = initial?.id ?: "goal-${System.currentTimeMillis()}",
                            title = title.trim().ifEmpty { "Progress" },
                            current = cur,
                            target = tgt,
                            unit = unit.trim().ifEmpty { "" },
                        )
                    )
                },
                colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = OneColors.TextOnAccent)
            ) { Text("Save") }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (onDelete != null) {
                    TextButton(onClick = onDelete) { Text("Delete", color = OneColors.Danger) }
                }
                TextButton(onClick = onDismiss) { Text("Cancel", color = OneColors.TextSecondary) }
            }
        }
    )
}

@Composable
private fun StorageDisksCard(
    stats: SystemStats,
    activeDisk: DiskStatItem?,
    accent: Color,
    diskMenuExpanded: Boolean,
    onExpandChange: (Boolean) -> Unit,
    onSelectDisk: (String) -> Unit,
) {
    TonalCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Storage Disks", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
            if (stats.disks.isNotEmpty()) {
                Box {
                    OutlinedButton(
                        onClick = { onExpandChange(true) },
                        modifier = Modifier.height(38.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp)
                    ) {
                        Text(
                            activeDisk?.mount?.trimEnd('\\') ?: "Select Disk",
                            fontSize = 12.5.sp,
                            fontFamily = FontFamily.Monospace
                        )
                        Icon(Icons.Outlined.ArrowDropDown, contentDescription = null, modifier = Modifier.size(18.dp))
                    }
                    DropdownMenu(
                        expanded = diskMenuExpanded,
                        onDismissRequest = { onExpandChange(false) },
                        modifier = Modifier.background(OneColors.SurfaceHigh)
                    ) {
                        stats.disks.forEach { disk ->
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        "${disk.name} — ${String.format(Locale.US, "%.0f/%.0f GB", disk.usedGb, disk.totalGb)} (${disk.percent.toInt()}%)",
                                        color = OneColors.TextPrimary,
                                        fontSize = 13.sp
                                    )
                                },
                                onClick = {
                                    onSelectDisk(disk.mount)
                                    onExpandChange(false)
                                }
                            )
                        }
                    }
                }
            }
        }

        val dUsed = activeDisk?.usedGb ?: stats.diskUsedGb
        val dTotal = activeDisk?.totalGb ?: stats.diskTotalGb
        val dPct = activeDisk?.percent ?: stats.diskPercent
        val dName = activeDisk?.name ?: "Primary Disk (C:)"
        val animDisk by animateFloatAsState((dPct / 100f).coerceIn(0f, 1f), tween(250), label = "disk")
        val dColor = loadColorForPercent(dPct, accent)

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(dName, fontSize = 12.5.sp, color = OneColors.TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            Text(
                "${String.format("%.0f / %.0f GB", dUsed, dTotal)} (${dPct.toInt()}%)",
                fontSize = 12.5.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                color = dColor
            )
        }
        LinearProgressIndicator(
            progress = { animDisk },
            modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape),
            color = dColor,
            trackColor = OneColors.Canvas,
            strokeCap = StrokeCap.Round,
            gapSize = 0.dp,
            drawStopIndicator = {}
        )
    }
}

@Composable
private fun TemperaturesCard(cpuTemp: Float?, gpuTemp: Float?, accent: Color) {
    TonalCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Temperatures", fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
            if (cpuTemp == null) {
                Text(
                    "Core Temp / LHM for CPU",
                    fontSize = 10.5.sp,
                    color = OneColors.TextMuted
                )
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            TempBadge("CPU Die", cpuTemp, accent, Modifier.weight(1f))
            TempBadge("GPU Die", gpuTemp, accent, Modifier.weight(1f))
        }
    }
}

@Composable
private fun NetworkSpeedCard(downKbps: Float, upKbps: Float, accent: Color, compact: Boolean) {
    TonalCard {
        Text("Network", fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(OneColors.Canvas)
                    .border(1.dp, OneColors.BorderSubtle, RoundedCornerShape(10.dp))
                    .padding(if (compact) 10.dp else 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("Download ↓", fontSize = 11.5.sp, color = OneColors.TextMuted)
                Spacer(Modifier.height(4.dp))
                Text(
                    formatSpeed(downKbps),
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    color = accent
                )
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(OneColors.Canvas)
                    .border(1.dp, OneColors.BorderSubtle, RoundedCornerShape(10.dp))
                    .padding(if (compact) 10.dp else 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("Upload ↑", fontSize = 11.5.sp, color = OneColors.TextMuted)
                Spacer(Modifier.height(4.dp))
                Text(
                    formatSpeed(upKbps),
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    color = OneColors.TextPrimary
                )
            }
        }
    }
}

@Composable
private fun HardwareBarTile(
    metric: PieMetric,
    accent: Color,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val animPct by animateFloatAsState(
        targetValue = (metric.percent / 100f).coerceIn(0f, 1f),
        animationSpec = tween(250),
        label = "hw_${metric.label}"
    )
    val barColor = loadColorForPercent(metric.percent, accent)

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = OneColors.Surface,
        border = BorderStroke(1.dp, OneColors.BorderSubtle),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = if (compact) 10.dp else 12.dp),
            verticalArrangement = Arrangement.spacedBy(if (compact) 5.dp else 7.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = metric.label,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = OneColors.TextSecondary
                )
                Text(
                    text = "${metric.percent.toInt()}%",
                    fontSize = if (compact) 16.sp else 18.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    color = barColor
                )
            }
            LinearProgressIndicator(
                progress = { animPct },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(5.dp)
                    .clip(CircleShape),
                color = barColor,
                trackColor = OneColors.Canvas,
                strokeCap = StrokeCap.Round,
                gapSize = 0.dp,
                drawStopIndicator = {}
            )
            Text(
                text = metric.sublabel,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                color = OneColors.TextMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun MetricBarCard(
    title: String,
    subtitle: String,
    valueLabel: String,
    detail: String,
    percent: Float,
    accent: Color,
    compact: Boolean,
) {
    val animPct by animateFloatAsState(targetValue = (percent / 100f).coerceIn(0f, 1f), animationSpec = tween(250), label = title)
    val barColor = loadColorForPercent(percent, accent)

    TonalCard {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 8.dp)) {
                Text(title, fontSize = if (compact) 14.sp else 15.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                if (!compact) {
                    Text(subtitle, fontSize = 12.sp, color = OneColors.TextMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (detail.isNotEmpty()) {
                    Text(detail, fontSize = 13.sp, fontFamily = FontFamily.Monospace, color = OneColors.TextSecondary)
                }
                Text(valueLabel, fontSize = if (compact) 16.sp else 18.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, color = barColor)
            }
        }
        LinearProgressIndicator(
            progress = { animPct },
            modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape),
            color = barColor,
            trackColor = OneColors.Canvas,
            strokeCap = StrokeCap.Round,
            gapSize = 0.dp,
            drawStopIndicator = {}
        )
    }
}

@Composable
private fun TempBadge(label: String, tempC: Float?, accent: Color, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(OneColors.Canvas)
            .border(1.dp, OneColors.BorderSubtle, RoundedCornerShape(10.dp))
            .padding(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(label, fontSize = 11.5.sp, color = OneColors.TextMuted)
        Spacer(Modifier.height(4.dp))
        Text(
            text = tempC?.let { "${it.toInt()}°C" } ?: "—",
            fontSize = 19.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
            color = tempC?.let { tempColor(it, accent) } ?: OneColors.TextMuted
        )
    }
}

private data class PieMetric(val label: String, val percent: Float, val sublabel: String)

@Composable
private fun NowPlayingCard(
    nowPlaying: NowPlayingInfo?,
    connected: Boolean,
    accent: Color,
    compact: Boolean,
    onMediaAction: (String) -> Unit,
) {
    TonalCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(if (compact) 36.dp else 42.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(accent.copy(alpha = 0.14f))
                    .border(1.dp, accent.copy(alpha = 0.35f), RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Outlined.MusicNote,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(20.dp)
                )
            }

            Column(Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = nowPlaying?.title ?: if (connected) "Nothing playing on PC" else "PC Now Playing",
                        fontSize = if (compact) 13.sp else 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (nowPlaying != null) OneColors.TextPrimary else OneColors.TextMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (nowPlaying != null && nowPlaying.appName.isNotBlank()) {
                        Surface(
                            shape = CircleShape,
                            color = OneColors.SurfaceHigh,
                            border = BorderStroke(1.dp, OneColors.BorderSubtle)
                        ) {
                            Text(
                                text = nowPlaying.appName,
                                fontSize = 9.5.sp,
                                color = OneColors.TextSecondary,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                            )
                        }
                    }
                }
                if (nowPlaying != null && nowPlaying.artist.isNotBlank()) {
                    Text(
                        text = nowPlaying.artist,
                        fontSize = 11.5.sp,
                        color = OneColors.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            if (connected) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    IconButton(onClick = { onMediaAction("prev") }, modifier = Modifier.size(34.dp)) {
                        Icon(Icons.Outlined.SkipPrevious, contentDescription = "Previous", tint = OneColors.TextSecondary, modifier = Modifier.size(18.dp))
                    }
                    FilledTonalIconButton(
                        onClick = { onMediaAction("play_pause") },
                        modifier = Modifier.size(36.dp),
                        colors = IconButtonDefaults.filledTonalIconButtonColors(
                            containerColor = accent.copy(alpha = 0.18f),
                            contentColor = accent
                        )
                    ) {
                        Icon(
                            if (nowPlaying?.isPlaying == true) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,
                            contentDescription = "Play/Pause",
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    IconButton(onClick = { onMediaAction("next") }, modifier = Modifier.size(34.dp)) {
                        Icon(Icons.Outlined.SkipNext, contentDescription = "Next", tint = OneColors.TextSecondary, modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun LandscapeDockView(
    client: OneControllClient,
    stats: SystemStats,
    activeDisk: DiskStatItem?,
    connected: Boolean,
    accent: Color,
    nowMs: Long,
    visibleMap: Map<String, Boolean>,
    remoteAiTrackers: List<RemoteAiTracker>,
    aiTrackers: List<AiCreditTracker>,
    progressGoals: List<CustomProgressGoal>,
    onMediaAction: (String) -> Unit,
    onSwitchAudioOutput: () -> Unit,
    onExitFullscreen: () -> Unit,
) {
    val context = LocalContext.current
    val appPrefs = remember { context.getSharedPreferences("onecontroll_prefs", Context.MODE_PRIVATE) }
    val commands by client.commands.collectAsState()
    val scope = rememberCoroutineScope()
    val scrollState = rememberScrollState()
    val isCompactScroll by remember { derivedStateOf { scrollState.value > 24 } }

    LaunchedEffect(connected) {
        if (connected) client.requestCommands()
    }

    var macroIconSize by remember { mutableStateOf(appPrefs.getString("macro_icon_size", "medium") ?: "medium") }
    var macroColumns by remember { mutableIntStateOf(appPrefs.getInt("macro_dock_columns", 4)) }
    var macroConfirmDestructive by remember { mutableStateOf(appPrefs.getBoolean("macro_confirm_destructive", true)) }
    var macroHiddenIds by remember { mutableStateOf(appPrefs.getStringSet("macro_hidden_ids", emptySet()) ?: emptySet()) }
    var showDockMixer by remember { mutableStateOf(false) }
    val audioSessions by client.audioSessions.collectAsState()
    val masterVolume by client.volumeLevel.collectAsState()
    val masterMuted by client.volumeMuted.collectAsState()

    DisposableEffect(appPrefs) {
        val l = android.content.SharedPreferences.OnSharedPreferenceChangeListener { p, _ ->
            macroIconSize = p.getString("macro_icon_size", "medium") ?: "medium"
            macroColumns = p.getInt("macro_dock_columns", 4)
            macroConfirmDestructive = p.getBoolean("macro_confirm_destructive", true)
            macroHiddenIds = p.getStringSet("macro_hidden_ids", emptySet()) ?: emptySet()
        }
        appPrefs.registerOnSharedPreferenceChangeListener(l)
        onDispose { appPrefs.unregisterOnSharedPreferenceChangeListener(l) }
    }

    val macroItems = remember(commands, macroHiddenIds, connected) {
        buildMacroPadCatalog(client, commands).filter { it.id !in macroHiddenIds }
    }

    val timeStr = remember(nowMs / 1000L) {
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(nowMs))
    }
    val secStr = remember(nowMs / 1000L) {
        SimpleDateFormat(":ss", Locale.getDefault()).format(Date(nowMs))
    }
    val dateStr = remember(nowMs / 60000L) {
        SimpleDateFormat("EEE, MMM d", Locale.getDefault()).format(Date(nowMs))
    }
    val uptimeStr = remember(stats.uptimeSecs) {
        val hrs = stats.uptimeSecs / 3600L
        val mins = (stats.uptimeSecs % 3600L) / 60L
        if (hrs > 0) "${hrs}h ${mins}m" else "${mins}m"
    }

    val allPies = buildList {
        if (visibleMap["cpu"] == true) add(PieMetric("CPU", stats.cpuPercent, stats.cpuTempC?.let { "${it.toInt()}°C" } ?: "Load"))
        if (visibleMap["gpu"] == true) add(PieMetric("GPU", stats.gpuPercent, stats.gpuTempC?.let { "${it.toInt()}°C" } ?: "Load"))
        if (visibleMap["ram"] == true) add(PieMetric("RAM", stats.ramPercent, String.format(Locale.US, "%.1f/%.0fG", stats.ramUsedGb, stats.ramTotalGb)))
        if (visibleMap["vram"] == true) add(PieMetric("VRAM", stats.vramPercent, "${stats.vramUsedMb}/${stats.vramTotalMb}M"))
        if (visibleMap["disks"] == true) {
            val mount = activeDisk?.mount?.trimEnd('\\') ?: "C:"
            val u = activeDisk?.usedGb ?: stats.diskUsedGb
            val t = activeDisk?.totalGb ?: stats.diskTotalGb
            val p = activeDisk?.percent ?: stats.diskPercent
            add(PieMetric("Disk $mount", p, String.format(Locale.US, "%.0f/%.0fG", u, t)))
        }
    }

    val visibleWireless = remember(stats.wirelessBatteries) {
        stats.wirelessBatteries.filter { !it.hidden && it.connected }
    }

    val dockBars = buildList {
        if (visibleMap["ai_credits"] == true) {
            remoteAiTrackers.filter { it.error == null }.forEach { rt ->
                val pct = ((rt.remaining / rt.total) * 100f).coerceIn(0f, 100f)
                add(Triple(rt.name, "${formatCompactNum(rt.remaining)}${if (rt.unit == "%") "%" else " ${rt.unit}"}", pct to remainingColorForPercent(pct, accent)))
            }
            aiTrackers.forEach { t ->
                val pct = ((t.remaining / t.total) * 100f).coerceIn(0f, 100f)
                add(Triple(t.name, "${formatCompactNum(t.remaining)} ${t.unit}", pct to remainingColorForPercent(pct, accent)))
            }
        }
        if (visibleMap["custom_progress"] == true) {
            progressGoals.forEach { g ->
                val pct = ((g.current / g.target) * 100f).coerceIn(0f, 100f)
                add(Triple(g.title, "${formatCompactNum(g.current)}/${formatCompactNum(g.target)}", pct to if (pct >= 100f) OneColors.Success else accent))
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(OneColors.Canvas)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Sticky Top Utility Bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(if (connected) OneColors.Success else OneColors.Warning)
                )
                Text(
                    text = if (isCompactScroll && visibleMap["clock"] == true) "$timeStr · $uptimeStr" else if (connected) "LIVE · $uptimeStr" else "OFFLINE",
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    color = if (connected) OneColors.Success else OneColors.Warning
                )
            }

            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (visibleMap["network"] == true) {
                    Surface(
                        shape = CircleShape,
                        color = OneColors.Surface,
                        border = BorderStroke(1.dp, OneColors.BorderSubtle)
                    ) {
                        Text(
                            text = "↓ ${formatSpeed(stats.netDownKbps)}  ↑ ${formatSpeed(stats.netUpKbps)}",
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Medium,
                            color = accent,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }
                if (visibleMap["temps"] == true && (stats.cpuTempC != null || stats.gpuTempC != null)) {
                    Surface(
                        shape = CircleShape,
                        color = OneColors.Surface,
                        border = BorderStroke(1.dp, OneColors.BorderSubtle)
                    ) {
                        val tempText = buildList {
                            stats.cpuTempC?.let { add("CPU ${it.toInt()}°C") }
                            stats.gpuTempC?.let { add("GPU ${it.toInt()}°C") }
                        }.joinToString(" · ")
                        Text(
                            text = tempText,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = OneColors.TextSecondary,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }
                if (connected) {
                    Surface(
                        onClick = onSwitchAudioOutput,
                        shape = CircleShape,
                        color = OneColors.Surface,
                        border = BorderStroke(1.dp, OneColors.BorderSubtle)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(Icons.Outlined.Headphones, contentDescription = null, tint = accent, modifier = Modifier.size(13.dp))
                            Text(
                                text = stats.audioOutputName.ifBlank { "Switch Audio" }.take(18),
                                fontSize = 11.sp,
                                color = OneColors.TextSecondary,
                                maxLines = 1
                            )
                        }
                    }
                    Surface(
                        onClick = {
                            val next = !showDockMixer
                            showDockMixer = next
                            if (next) {
                                client.requestVolume()
                                client.requestAudioSessions()
                            }
                        },
                        shape = CircleShape,
                        color = if (showDockMixer) accent.copy(alpha = 0.18f) else OneColors.Surface,
                        border = BorderStroke(1.dp, if (showDockMixer) accent.copy(alpha = 0.55f) else OneColors.BorderSubtle)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(Icons.Outlined.Tune, contentDescription = null, tint = accent, modifier = Modifier.size(13.dp))
                            Text(
                                text = if (audioSessions.isNotEmpty()) "Mixer (${audioSessions.size})" else "Mixer",
                                fontSize = 11.sp,
                                fontWeight = if (showDockMixer) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (showDockMixer) accent else OneColors.TextSecondary,
                                maxLines = 1
                            )
                            Icon(
                                if (showDockMixer) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                                contentDescription = null,
                                tint = if (showDockMixer) accent else OneColors.TextMuted,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }
                }
                Surface(
                    onClick = {
                        scope.launch {
                            scrollState.animateScrollTo(if (isCompactScroll) 0 else scrollState.maxValue)
                        }
                    },
                    shape = CircleShape,
                    color = accent.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, accent.copy(alpha = 0.4f))
                ) {
                    Text(
                        text = if (isCompactScroll) "↑ Stats" else "Macros ↓",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = accent,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }

            FilledTonalButton(
                onClick = onExitFullscreen,
                shape = CircleShape,
                modifier = Modifier.height(32.dp),
                contentPadding = PaddingValues(horizontal = 11.dp, vertical = 0.dp),
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = OneColors.SurfaceHigh,
                    contentColor = OneColors.TextPrimary
                )
            ) {
                Icon(Icons.Outlined.FullscreenExit, contentDescription = null, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(4.dp))
                Text("Exit", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        // Expandable Per-App Audio Mixer Dropdown
        AnimatedVisibility(visible = showDockMixer && connected) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = OneColors.Surface,
                border = BorderStroke(1.dp, accent.copy(alpha = 0.35f))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    // Header + Master Volume row
                    var masterLocal by remember { mutableFloatStateOf(masterVolume.toFloat()) }
                    var masterDragging by remember { mutableStateOf(false) }
                    var masterTouchMs by remember { mutableLongStateOf(0L) }
                    var masterSentMs by remember { mutableLongStateOf(0L) }
                    LaunchedEffect(masterVolume) {
                        val settled = System.currentTimeMillis() - masterTouchMs > 500L
                        if (!masterDragging && settled) masterLocal = masterVolume.toFloat()
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        IconButton(
                            onClick = { client.pressKey("vol_mute") },
                            modifier = Modifier.size(30.dp)
                        ) {
                            Icon(
                                if (masterMuted) Icons.AutoMirrored.Outlined.VolumeOff else Icons.AutoMirrored.Outlined.VolumeUp,
                                contentDescription = "Mute Master",
                                tint = if (masterMuted) OneColors.Danger else accent,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Text(
                            "Master",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = OneColors.TextPrimary,
                            modifier = Modifier.width(54.dp)
                        )
                        Slider(
                            value = masterLocal,
                            onValueChange = {
                                masterDragging = true
                                masterTouchMs = System.currentTimeMillis()
                                masterLocal = it
                                if (masterTouchMs - masterSentMs >= 55L) {
                                    masterSentMs = masterTouchMs
                                    client.setVolume(it.toInt())
                                }
                            },
                            onValueChangeFinished = {
                                masterDragging = false
                                masterTouchMs = System.currentTimeMillis()
                                client.setVolume(masterLocal.toInt())
                            },
                            valueRange = 0f..100f,
                            modifier = Modifier.weight(1f).height(26.dp),
                            colors = SliderDefaults.colors(
                                thumbColor = if (masterMuted) OneColors.Danger else accent,
                                activeTrackColor = if (masterMuted) OneColors.Danger else accent,
                                inactiveTrackColor = OneColors.SurfaceHigh
                            )
                        )
                        Text(
                            "${masterLocal.toInt()}%",
                            fontSize = 11.5.sp,
                            fontFamily = FontFamily.Monospace,
                            color = OneColors.TextSecondary,
                            modifier = Modifier.width(36.dp)
                        )
                        IconButton(
                            onClick = {
                                client.requestVolume()
                                client.requestAudioSessions()
                            },
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(Icons.Outlined.Refresh, contentDescription = "Refresh", tint = OneColors.TextSecondary, modifier = Modifier.size(16.dp))
                        }
                        IconButton(
                            onClick = { showDockMixer = false },
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(Icons.Outlined.Close, contentDescription = "Close", tint = OneColors.TextMuted, modifier = Modifier.size(16.dp))
                        }
                    }

                    HorizontalDivider(color = OneColors.BorderSubtle)

                    if (audioSessions.isEmpty()) {
                        Text(
                            "No active audio apps detected on PC right now.",
                            fontSize = 11.5.sp,
                            color = OneColors.TextMuted,
                            modifier = Modifier.padding(vertical = 4.dp)
                        )
                    } else {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 155.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            audioSessions.chunked(2).forEach { pair ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    pair.forEach { app ->
                                        key(app.pid, app.name) {
                                            var localVol by remember { mutableFloatStateOf(app.volume.toFloat()) }
                                            var isDragging by remember { mutableStateOf(false) }
                                            var lastTouchMs by remember { mutableLongStateOf(0L) }
                                            var lastSentMs by remember { mutableLongStateOf(0L) }
                                            LaunchedEffect(app.volume) {
                                                val settled = System.currentTimeMillis() - lastTouchMs > 500L
                                                if (!isDragging && settled) localVol = app.volume.toFloat()
                                            }
                                            Surface(
                                                modifier = Modifier.weight(1f),
                                                shape = RoundedCornerShape(10.dp),
                                                color = OneColors.Canvas,
                                                border = BorderStroke(1.dp, OneColors.BorderSubtle)
                                            ) {
                                                Row(
                                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                                ) {
                                                    IconButton(
                                                        onClick = { client.setAppMute(app.pid, !app.muted) },
                                                        modifier = Modifier.size(26.dp)
                                                    ) {
                                                        Icon(
                                                            if (app.muted) Icons.AutoMirrored.Outlined.VolumeOff else Icons.AutoMirrored.Outlined.VolumeUp,
                                                            contentDescription = "Mute ${app.name}",
                                                            tint = if (app.muted) OneColors.Danger else accent,
                                                            modifier = Modifier.size(15.dp)
                                                        )
                                                    }
                                                    Column(modifier = Modifier.weight(1f)) {
                                                        Row(
                                                            modifier = Modifier.fillMaxWidth(),
                                                            horizontalArrangement = Arrangement.SpaceBetween
                                                        ) {
                                                            Text(
                                                                app.name,
                                                                fontSize = 11.sp,
                                                                fontWeight = FontWeight.Medium,
                                                                color = OneColors.TextPrimary,
                                                                maxLines = 1,
                                                                overflow = TextOverflow.Ellipsis,
                                                                modifier = Modifier.weight(1f)
                                                            )
                                                            Text(
                                                                "${localVol.toInt()}%",
                                                                fontSize = 10.5.sp,
                                                                fontFamily = FontFamily.Monospace,
                                                                color = OneColors.TextSecondary
                                                            )
                                                        }
                                                        Slider(
                                                            value = localVol,
                                                            onValueChange = {
                                                                isDragging = true
                                                                lastTouchMs = System.currentTimeMillis()
                                                                localVol = it
                                                                if (lastTouchMs - lastSentMs >= 55L) {
                                                                    lastSentMs = lastTouchMs
                                                                    client.setAppVolume(app.pid, it.toInt())
                                                                }
                                                            },
                                                            onValueChangeFinished = {
                                                                isDragging = false
                                                                lastTouchMs = System.currentTimeMillis()
                                                                client.setAppVolume(app.pid, localVol.toInt())
                                                            },
                                                            valueRange = 0f..100f,
                                                            modifier = Modifier.fillMaxWidth().height(22.dp),
                                                            colors = SliderDefaults.colors(
                                                                thumbColor = if (app.muted) OneColors.Danger else accent,
                                                                activeTrackColor = if (app.muted) OneColors.Danger else accent,
                                                                inactiveTrackColor = OneColors.SurfaceHigh
                                                            )
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    if (pair.size == 1) {
                                        Spacer(Modifier.weight(1f))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Scrollable Dock Body: Expanded Stats at top -> Compact Stats on scroll + Macro Pad Dock below
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(scrollState),
            verticalArrangement = Arrangement.spacedBy(if (isCompactScroll) 8.dp else 10.dp)
        ) {
            // Section 1: Clock + Now Playing
            if (visibleMap["clock"] == true || visibleMap["now_playing"] != false) {
                val np = stats.nowPlaying
                if (isCompactScroll) {
                    // Compact single-line Clock + Now Playing strip
                    Surface(
                        shape = RoundedCornerShape(11.dp),
                        color = OneColors.Surface,
                        border = BorderStroke(1.dp, OneColors.BorderSubtle),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            if (visibleMap["clock"] == true) {
                                Text(
                                    text = "$timeStr$secStr",
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace,
                                    color = OneColors.TextPrimary
                                )
                            }
                            if (visibleMap["now_playing"] != false) {
                                Icon(Icons.Outlined.MusicNote, contentDescription = null, tint = accent, modifier = Modifier.size(14.dp))
                                Text(
                                    text = np?.let { "${it.title}${if (it.artist.isNotBlank()) " — ${it.artist}" else ""}" } ?: "Nothing playing",
                                    fontSize = 12.sp,
                                    color = if (np != null) OneColors.TextPrimary else OneColors.TextMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                if (connected) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                                        IconButton(onClick = { onMediaAction("prev") }, modifier = Modifier.size(28.dp)) {
                                            Icon(Icons.Outlined.SkipPrevious, contentDescription = "Prev", tint = OneColors.TextSecondary, modifier = Modifier.size(16.dp))
                                        }
                                        IconButton(onClick = { onMediaAction("play_pause") }, modifier = Modifier.size(28.dp)) {
                                            Icon(if (np?.isPlaying == true) Icons.Outlined.Pause else Icons.Outlined.PlayArrow, contentDescription = "Play/Pause", tint = accent, modifier = Modifier.size(18.dp))
                                        }
                                        IconButton(onClick = { onMediaAction("next") }, modifier = Modifier.size(28.dp)) {
                                            Icon(Icons.Outlined.SkipNext, contentDescription = "Next", tint = OneColors.TextSecondary, modifier = Modifier.size(16.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    // Expanded Hero Clock + Now Playing Row
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        if (visibleMap["clock"] == true) {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = OneColors.Surface,
                                border = BorderStroke(1.dp, OneColors.BorderSubtle),
                                modifier = Modifier.weight(0.42f)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Row(verticalAlignment = Alignment.Bottom) {
                                        Text(
                                            text = timeStr,
                                            fontSize = 32.sp,
                                            fontWeight = FontWeight.Bold,
                                            fontFamily = FontFamily.Monospace,
                                            color = OneColors.TextPrimary
                                        )
                                        Text(
                                            text = secStr,
                                            fontSize = 15.sp,
                                            fontWeight = FontWeight.Medium,
                                            fontFamily = FontFamily.Monospace,
                                            color = accent,
                                            modifier = Modifier.padding(bottom = 3.dp, start = 2.dp)
                                        )
                                    }
                                    Text(dateStr, fontSize = 12.sp, color = OneColors.TextSecondary)
                                }
                            }
                        }

                        if (visibleMap["now_playing"] != false) {
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = OneColors.Surface,
                                border = BorderStroke(1.dp, if (np != null) accent.copy(alpha = 0.35f) else OneColors.BorderSubtle),
                                modifier = Modifier.weight(0.58f)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(36.dp)
                                            .clip(RoundedCornerShape(9.dp))
                                            .background(accent.copy(alpha = 0.14f)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(Icons.Outlined.MusicNote, contentDescription = null, tint = accent, modifier = Modifier.size(18.dp))
                                    }
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            text = np?.title ?: "Nothing playing",
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (np != null) OneColors.TextPrimary else OneColors.TextMuted,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = np?.artist?.ifBlank { np.appName } ?: "PC Media",
                                            fontSize = 11.sp,
                                            color = OneColors.TextSecondary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    if (connected) {
                                        Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                                            IconButton(onClick = { onMediaAction("prev") }, modifier = Modifier.size(30.dp)) {
                                                Icon(Icons.Outlined.SkipPrevious, contentDescription = "Prev", tint = OneColors.TextSecondary, modifier = Modifier.size(18.dp))
                                            }
                                            FilledTonalIconButton(
                                                onClick = { onMediaAction("play_pause") },
                                                modifier = Modifier.size(32.dp),
                                                colors = IconButtonDefaults.filledTonalIconButtonColors(
                                                    containerColor = accent.copy(alpha = 0.18f),
                                                    contentColor = accent
                                                )
                                            ) {
                                                Icon(if (np?.isPlaying == true) Icons.Outlined.Pause else Icons.Outlined.PlayArrow, contentDescription = "Play/Pause", modifier = Modifier.size(18.dp))
                                            }
                                            IconButton(onClick = { onMediaAction("next") }, modifier = Modifier.size(30.dp)) {
                                                Icon(Icons.Outlined.SkipNext, contentDescription = "Next", tint = OneColors.TextSecondary, modifier = Modifier.size(18.dp))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Section 2: Hardware Vitals (Expanded Rings -> Compact Horizontal Bars when scrolled)
            if (allPies.isNotEmpty()) {
                if (isCompactScroll) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        allPies.forEach { item ->
                            HardwareBarTile(
                                metric = item,
                                accent = accent,
                                compact = true,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                } else {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(152.dp)
                    ) {
                        allPies.forEach { item ->
                            DockAdaptiveRingTile(
                                metric = item,
                                accent = accent,
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                            )
                        }
                    }
                }
            }

            // Section 3: Wireless Devices Strip
            if (visibleMap["wireless_charges"] == true && visibleWireless.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    visibleWireless.forEach { dev ->
                        val dColor = resolveDeviceColor(dev, true, accent)
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = OneColors.Surface,
                            border = BorderStroke(1.dp, dColor.copy(alpha = 0.35f))
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = if (isCompactScroll) 8.dp else 11.dp, vertical = if (isCompactScroll) 5.dp else 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(wirelessDeviceIcon(dev.kind), contentDescription = null, tint = dColor, modifier = Modifier.size(14.dp))
                                Text(dev.name, fontSize = 11.5.sp, fontWeight = FontWeight.Medium, color = OneColors.TextPrimary, maxLines = 1)
                                Text("${dev.percent}%", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, color = dColor)
                            }
                        }
                    }
                }
            }

            // Section 4: AI Credits & Progress Trackers (clean 2-column grid so all enabled trackers fit cleanly)
            if (dockBars.isNotEmpty()) {
                dockBars.chunked(2).forEach { pair ->
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        pair.forEach { (label, valText, pctPair) ->
                            val (pct, color) = pctPair
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(OneColors.Surface)
                                    .border(1.dp, OneColors.BorderSubtle, RoundedCornerShape(10.dp))
                                    .padding(horizontal = 11.dp, vertical = if (isCompactScroll) 6.dp else 8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = label,
                                        fontSize = 11.5.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = OneColors.TextPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Text(
                                        text = valText,
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.SemiBold,
                                        color = color
                                    )
                                }
                                LinearProgressIndicator(
                                    progress = { (pct / 100f).coerceIn(0f, 1f) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(if (isCompactScroll) 4.dp else 5.dp)
                                        .clip(CircleShape),
                                    color = color,
                                    trackColor = OneColors.Canvas,
                                    strokeCap = StrokeCap.Round,
                                    gapSize = 0.dp,
                                    drawStopIndicator = {}
                                )
                            }
                        }
                        if (pair.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            }

            // Section 5: Macro Pad Dock (scrollable right below stats!)
            if (macroItems.isNotEmpty()) {
                HorizontalDivider(color = OneColors.BorderSubtle, modifier = Modifier.padding(top = 4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Macro Pad",
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = OneColors.TextPrimary
                    )
                    Text(
                        "${macroItems.size} actions",
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = OneColors.TextMuted
                    )
                }
                MacroPadDockGrid(
                    items = macroItems,
                    connected = connected,
                    columns = macroColumns,
                    iconSizePref = macroIconSize,
                    confirmDestructive = macroConfirmDestructive,
                )
            }
        }
    }
}

@Composable
private fun DockAdaptiveRingTile(
    metric: PieMetric,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    val sweep by animateFloatAsState(
        targetValue = (metric.percent.coerceIn(0f, 100f) / 100f) * 360f,
        animationSpec = tween(260),
        label = "dock_${metric.label}"
    )
    val sliceColor = loadColorForPercent(metric.percent, accent)

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = OneColors.Surface,
        border = BorderStroke(1.dp, OneColors.BorderSubtle),
        modifier = modifier
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            contentAlignment = Alignment.Center
        ) {
            val ringSize = minOf(maxWidth - 12.dp, maxHeight - 46.dp).coerceIn(52.dp, 118.dp)
            val strokeW = (ringSize.value * 0.105f).dp.coerceIn(6.dp, 11.dp)
            val valFont = (ringSize.value * 0.21f).toInt().coerceIn(13, 22)

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text(
                    text = metric.label,
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = OneColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(6.dp))
                Box(modifier = Modifier.size(ringSize), contentAlignment = Alignment.Center) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val sw = strokeW.toPx()
                        val inset = sw / 2f
                        val arcSize = Size(size.width - sw, size.height - sw)
                        drawArc(
                            color = OneColors.Canvas,
                            startAngle = -90f,
                            sweepAngle = 360f,
                            useCenter = false,
                            topLeft = Offset(inset, inset),
                            size = arcSize,
                            style = Stroke(width = sw, cap = StrokeCap.Round)
                        )
                        drawArc(
                            color = sliceColor,
                            startAngle = -90f,
                            sweepAngle = sweep,
                            useCenter = false,
                            topLeft = Offset(inset, inset),
                            size = arcSize,
                            style = Stroke(width = sw, cap = StrokeCap.Round)
                        )
                    }
                    Text(
                        text = "${metric.percent.toInt()}%",
                        fontSize = valFont.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        color = OneColors.TextPrimary
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    text = metric.sublabel,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = OneColors.TextMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun PieChartTile(
    metric: PieMetric,
    accent: Color,
    ringSize: Dp,
    strokeWidth: Dp,
    valueFontSize: Int,
    modifier: Modifier = Modifier,
) {
    val sweep by animateFloatAsState(
        targetValue = (metric.percent.coerceIn(0f, 100f) / 100f) * 360f,
        animationSpec = tween(260),
        label = metric.label
    )
    val sliceColor = loadColorForPercent(metric.percent, accent)

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = OneColors.Surface,
        border = BorderStroke(1.dp, OneColors.BorderSubtle),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(metric.label, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary, maxLines = 1)
            Spacer(Modifier.height(8.dp))
            Box(modifier = Modifier.size(ringSize), contentAlignment = Alignment.Center) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val sw = strokeWidth.toPx()
                    val pad = sw / 2f
                    val arcSize = Size(size.width - sw, size.height - sw)
                    val topLeft = Offset(pad, pad)
                    drawArc(
                        color = OneColors.Canvas,
                        startAngle = 0f,
                        sweepAngle = 360f,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = sw, cap = StrokeCap.Round)
                    )
                    drawArc(
                        color = sliceColor,
                        startAngle = -90f,
                        sweepAngle = sweep,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = sw, cap = StrokeCap.Round)
                    )
                }
                Text(
                    text = "${metric.percent.toInt()}%",
                    fontSize = valueFontSize.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    color = OneColors.TextPrimary
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = metric.sublabel,
                fontSize = 11.5.sp,
                fontFamily = FontFamily.Monospace,
                color = OneColors.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}


private fun parseHexColorOrNull(hex: String): Color? {
    val clean = hex.trim().removePrefix("#")
    if (clean.length != 6) return null
    return runCatching {
        val rgb = clean.toLong(16)
        Color(0xFF000000L or rgb)
    }.getOrNull()
}

private fun wirelessDeviceIcon(kind: String) = when (kind) {
    "laptop" -> Icons.Outlined.Laptop
    "audio" -> Icons.Outlined.Headphones
    "mouse" -> Icons.Outlined.Mouse
    "keyboard" -> Icons.Outlined.Keyboard
    "controller" -> Icons.Outlined.SportsEsports
    "phone" -> Icons.Outlined.Smartphone
    "pen" -> Icons.Outlined.Edit
    else -> Icons.Outlined.Bluetooth
}

private fun formatDurationHoursShort(hours: Float): String {
    return when {
        hours >= 48f -> {
            val d = (hours / 24f).toInt()
            val h = (hours % 24f).toInt()
            if (h > 0) "~${d}d ${h}h" else "~${d}d"
        }
        hours >= 1f -> {
            val h = hours.toInt()
            val m = ((hours - h) * 60f).roundToInt()
            if (m >= 10 && h < 12) "~${h}h ${m}m" else "~${h}h"
        }
        else -> "~${(hours * 60f).roundToInt().coerceAtLeast(1)}m"
    }
}

private fun resolveDeviceColor(
    dev: WirelessBattery,
    useBrandColors: Boolean,
    accent: Color,
): Color {
    if (!dev.connected) return OneColors.TextMuted
    if (dev.full) return OneColors.Success
    if (!dev.charging && dev.percent <= 15) return OneColors.Danger
    if (!dev.charging && dev.percent <= 25) return OneColors.Warning
    if (useBrandColors) {
        parseHexColorOrNull(dev.brandColor)?.let { return it }
    }
    return accent
}

@Composable
private fun WirelessChargesCard(
    devices: List<WirelessBattery>,
    alertSettings: WirelessAlertSettings,
    backendLabel: String,
    connected: Boolean,
    accent: Color,
    compact: Boolean,
    prefs: android.content.SharedPreferences,
    onRefresh: () -> Unit,
    onSetDevicePref: (key: String, alias: String?, hidden: Boolean?, alertThreshold: Int?) -> Unit,
    onSetAlertSettings: (defaultThreshold: Int, warn105: Boolean, notifyFull: Boolean) -> Unit,
    onClearHistory: (key: String?) -> Unit,
) {
    var displayStyle by remember { mutableStateOf(prefs.getString("wireless_style", "list") ?: "list") }
    var useBrandColors by remember { mutableStateOf(prefs.getBoolean("wireless_brand_colors", true)) }
    var dimSleeping by remember { mutableStateOf(prefs.getBoolean("wireless_dim_sleeping", true)) }
    var showDisconnected by remember { mutableStateOf(prefs.getBoolean("wireless_show_disconnected", false)) }

    DisposableEffect(prefs) {
        val l = android.content.SharedPreferences.OnSharedPreferenceChangeListener { p, _ ->
            displayStyle = p.getString("wireless_style", "list") ?: "list"
            useBrandColors = p.getBoolean("wireless_brand_colors", true)
            dimSleeping = p.getBoolean("wireless_dim_sleeping", true)
            showDisconnected = p.getBoolean("wireless_show_disconnected", false)
        }
        prefs.registerOnSharedPreferenceChangeListener(l)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(l) }
    }

    var selectedDeviceKey by remember { mutableStateOf<String?>(null) }
    var showSettingsDialog by remember { mutableStateOf(false) }

    val visibleDevices = remember(devices, showDisconnected) {
        devices.filter { !it.hidden && (showDisconnected || it.connected) }
    }
    val hiddenDevices = remember(devices) { devices.filter { it.hidden } }
    val selectedDevice = remember(devices, selectedDeviceKey) {
        selectedDeviceKey?.let { k -> devices.find { it.key == k } }
    }

    TonalCard {
        // Header row
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.BatteryChargingFull,
                        contentDescription = null,
                        tint = accent,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        "Wireless Devices",
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = OneColors.TextPrimary
                    )
                    if (connected && visibleDevices.isNotEmpty()) {
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = OneColors.SurfaceHigh,
                            border = BorderStroke(1.dp, OneColors.BorderSubtle)
                        ) {
                            Text(
                                text = "${visibleDevices.size}",
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = OneColors.TextSecondary,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 1.dp)
                            )
                        }
                    }
                }
                if (connected) {
                    Text(
                        text = backendLabel,
                        fontSize = 11.sp,
                        color = OneColors.TextMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                // Cycle display style: list -> compact -> rings
                IconButton(
                    onClick = {
                        val next = when (displayStyle) {
                            "list" -> "compact"
                            "compact" -> "rings"
                            else -> "list"
                        }
                        displayStyle = next
                        prefs.edit().putString("wireless_style", next).apply()
                    },
                    modifier = Modifier.size(38.dp)
                ) {
                    Icon(
                        imageVector = when (displayStyle) {
                            "compact" -> Icons.Outlined.GridView
                            "rings" -> Icons.Outlined.DonutLarge
                            else -> Icons.Outlined.ViewAgenda
                        },
                        contentDescription = "Switch view style",
                        tint = OneColors.TextSecondary,
                        modifier = Modifier.size(18.dp)
                    )
                }
                IconButton(
                    onClick = onRefresh,
                    enabled = connected,
                    modifier = Modifier.size(38.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Refresh,
                        contentDescription = "Refresh wireless batteries",
                        tint = if (connected) accent else OneColors.TextMuted,
                        modifier = Modifier.size(18.dp)
                    )
                }
                IconButton(
                    onClick = { showSettingsDialog = true },
                    modifier = Modifier.size(38.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Tune,
                        contentDescription = "Wireless device settings",
                        tint = OneColors.TextSecondary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }

        if (!connected || visibleDevices.isEmpty()) {
            Spacer(Modifier.height(if (compact) 4.dp else 8.dp))
            Text(
                text = if (!connected) "Connect to PC to monitor wireless mice, headsets, keyboards, controllers, and laptop battery."
                else "No wireless devices detected yet. Tap refresh or wake your wireless device.",
                fontSize = 12.sp,
                color = OneColors.TextMuted
            )
        } else {
            Spacer(Modifier.height(if (compact) 6.dp else 10.dp))
            when (displayStyle) {
                "compact" -> {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        visibleDevices.chunked(2).forEach { pair ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                pair.forEach { dev ->
                                    WirelessCompactTile(
                                        dev = dev,
                                        color = resolveDeviceColor(dev, useBrandColors, accent),
                                        dimmed = dimSleeping && (dev.asleep || !dev.connected),
                                        modifier = Modifier.weight(1f),
                                        onClick = { selectedDeviceKey = dev.key }
                                    )
                                }
                                if (pair.size == 1) Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }
                "rings" -> {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        visibleDevices.chunked(3).forEach { trio ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                trio.forEach { dev ->
                                    WirelessRingTile(
                                        dev = dev,
                                        color = resolveDeviceColor(dev, useBrandColors, accent),
                                        dimmed = dimSleeping && (dev.asleep || !dev.connected),
                                        modifier = Modifier.weight(1f),
                                        onClick = { selectedDeviceKey = dev.key }
                                    )
                                }
                                repeat(3 - trio.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }
                else -> {
                    Column(verticalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 10.dp)) {
                        visibleDevices.forEach { dev ->
                            WirelessDetailedRow(
                                dev = dev,
                                color = resolveDeviceColor(dev, useBrandColors, accent),
                                dimmed = dimSleeping && (dev.asleep || !dev.connected),
                                compact = compact,
                                onClick = { selectedDeviceKey = dev.key }
                            )
                        }
                    }
                }
            }
        }
    }

    if (selectedDevice != null) {
        WirelessDeviceDetailDialog(
            dev = selectedDevice,
            defaultAlertThreshold = alertSettings.defaultThreshold,
            color = resolveDeviceColor(selectedDevice, useBrandColors, accent),
            onDismiss = { selectedDeviceKey = null },
            onRename = { newAlias -> onSetDevicePref(selectedDevice.key, newAlias, null, null) },
            onSetThreshold = { thresh -> onSetDevicePref(selectedDevice.key, null, null, thresh) },
            onToggleHidden = { hide ->
                onSetDevicePref(selectedDevice.key, null, hide, null)
                if (hide) selectedDeviceKey = null
            },
            onClearHistory = { onClearHistory(selectedDevice.key) }
        )
    }

    if (showSettingsDialog) {
        WirelessSettingsDialog(
            displayStyle = displayStyle,
            useBrandColors = useBrandColors,
            dimSleeping = dimSleeping,
            showDisconnected = showDisconnected,
            alertSettings = alertSettings,
            hiddenDevices = hiddenDevices,
            onDismiss = { showSettingsDialog = false },
            onStyleChange = {
                displayStyle = it
                prefs.edit().putString("wireless_style", it).apply()
            },
            onBrandColorsChange = {
                useBrandColors = it
                prefs.edit().putBoolean("wireless_brand_colors", it).apply()
            },
            onDimSleepingChange = {
                dimSleeping = it
                prefs.edit().putBoolean("wireless_dim_sleeping", it).apply()
            },
            onShowDisconnectedChange = {
                showDisconnected = it
                prefs.edit().putBoolean("wireless_show_disconnected", it).apply()
            },
            onAlertSettingsChange = onSetAlertSettings,
            onUnhide = { key -> onSetDevicePref(key, null, false, null) },
            onClearAllHistory = { onClearHistory(null) }
        )
    }
}

@Composable
private fun WirelessIconBadge(
    dev: WirelessBattery,
    color: Color,
    size: Dp = 36.dp,
) {
    Box(modifier = Modifier.size(size)) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(10.dp))
                .background(color.copy(alpha = 0.14f))
                .border(1.dp, color.copy(alpha = 0.32f), RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = wirelessDeviceIcon(dev.kind),
                contentDescription = dev.kind,
                tint = color,
                modifier = Modifier.size(size * 0.52f)
            )
        }
        if (dev.badge.isNotEmpty()) {
            Surface(
                shape = RoundedCornerShape(4.dp),
                color = OneColors.Canvas,
                border = BorderStroke(1.dp, color.copy(alpha = 0.55f)),
                modifier = Modifier.align(Alignment.BottomEnd)
            ) {
                Text(
                    text = dev.badge,
                    fontSize = 7.5.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    color = color,
                    modifier = Modifier.padding(horizontal = 3.dp, vertical = 0.5.dp)
                )
            }
        }
    }
}

@Composable
private fun WirelessDetailedRow(
    dev: WirelessBattery,
    color: Color,
    dimmed: Boolean,
    compact: Boolean,
    onClick: () -> Unit,
) {
    val animFrac by animateFloatAsState(
        targetValue = (dev.percent / 100f).coerceIn(0f, 1f),
        animationSpec = tween(420),
        label = "batt_${dev.key}"
    )
    val subLine = remember(dev) {
        buildList {
            if (dev.detail.isNotBlank()) add(dev.detail)
            if (dev.asleep) add("Asleep")
            else if (!dev.connected) add("Offline")
            else {
                dev.estHoursLeft?.let { add("${formatDurationHoursShort(it)} left") }
                dev.drainPerHour?.let { add(String.format(Locale.US, "%.1f%%/hr", it)) }
                dev.healthPercent?.let { add("Health $it%") }
            }
        }.joinToString(" · ")
    }

    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(11.dp),
        color = OneColors.SurfaceHigh.copy(alpha = 0.55f),
        border = BorderStroke(1.dp, OneColors.BorderSubtle),
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (dimmed) 0.55f else 1f)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = if (compact) 8.dp else 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            WirelessIconBadge(dev = dev, color = color, size = if (compact) 32.dp else 36.dp)

            Column(modifier = Modifier.weight(1f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Text(
                            text = dev.name,
                            fontSize = if (compact) 12.5.sp else 13.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = OneColors.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (dev.via.isNotBlank()) {
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = OneColors.Surface,
                                border = BorderStroke(1.dp, OneColors.BorderSubtle)
                            ) {
                                Text(
                                    text = dev.via,
                                    fontSize = 9.5.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = OneColors.TextMuted,
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                                )
                            }
                        }
                    }

                    Spacer(Modifier.width(6.dp))

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        if (dev.full) {
                            Icon(
                                imageVector = Icons.Outlined.CheckCircle,
                                contentDescription = "Fully charged",
                                tint = OneColors.Success,
                                modifier = Modifier.size(14.dp)
                            )
                        } else if (dev.charging) {
                            Icon(
                                imageVector = Icons.Outlined.Bolt,
                                contentDescription = "Charging",
                                tint = Color(0xFF38BDF8),
                                modifier = Modifier.size(15.dp)
                            )
                        }
                        Text(
                            text = if (!dev.connected) "×" else "${dev.percent}%",
                            fontSize = if (compact) 12.5.sp else 13.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace,
                            color = color
                        )
                    }
                }

                if (subLine.isNotEmpty()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = subLine,
                        fontSize = 11.sp,
                        color = OneColors.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Spacer(Modifier.height(5.dp))
                LinearProgressIndicator(
                    progress = { animFrac },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(CircleShape),
                    color = if (dev.charging && !dev.full) Color(0xFF38BDF8) else color,
                    trackColor = OneColors.Canvas,
                    strokeCap = StrokeCap.Round,
                    gapSize = 0.dp,
                    drawStopIndicator = {}
                )
            }
        }
    }
}

@Composable
private fun WirelessCompactTile(
    dev: WirelessBattery,
    color: Color,
    dimmed: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val animFrac by animateFloatAsState(
        targetValue = (dev.percent / 100f).coerceIn(0f, 1f),
        animationSpec = tween(420),
        label = "tile_${dev.key}"
    )
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(11.dp),
        color = OneColors.SurfaceHigh.copy(alpha = 0.55f),
        border = BorderStroke(1.dp, OneColors.BorderSubtle),
        modifier = modifier.alpha(if (dimmed) 0.55f else 1f)
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                WirelessIconBadge(dev = dev, color = color, size = 28.dp)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    if (dev.full) {
                        Icon(Icons.Outlined.CheckCircle, contentDescription = null, tint = OneColors.Success, modifier = Modifier.size(13.dp))
                    } else if (dev.charging) {
                        Icon(Icons.Outlined.Bolt, contentDescription = null, tint = Color(0xFF38BDF8), modifier = Modifier.size(14.dp))
                    }
                    Text(
                        text = if (!dev.connected) "×" else "${dev.percent}%",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        color = color
                    )
                }
            }
            Text(
                text = dev.name,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = OneColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            LinearProgressIndicator(
                progress = { animFrac },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(CircleShape),
                color = if (dev.charging && !dev.full) Color(0xFF38BDF8) else color,
                trackColor = OneColors.Canvas,
                strokeCap = StrokeCap.Round,
                gapSize = 0.dp,
                drawStopIndicator = {}
            )
        }
    }
}

@Composable
private fun WirelessRingTile(
    dev: WirelessBattery,
    color: Color,
    dimmed: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val animPct by animateFloatAsState(
        targetValue = dev.percent.toFloat().coerceIn(0f, 100f),
        animationSpec = tween(420),
        label = "ring_${dev.key}"
    )
    val ringColor = if (dev.charging && !dev.full) Color(0xFF38BDF8) else color
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = OneColors.SurfaceHigh.copy(alpha = 0.55f),
        border = BorderStroke(1.dp, OneColors.BorderSubtle),
        modifier = modifier.alpha(if (dimmed) 0.55f else 1f)
    ) {
        Column(
            modifier = Modifier.padding(vertical = 10.dp, horizontal = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Box(modifier = Modifier.size(50.dp), contentAlignment = Alignment.Center) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val sw = 4.5.dp.toPx()
                    val inset = sw / 2f
                    val arcSize = Size(size.width - sw, size.height - sw)
                    drawArc(
                        color = OneColors.Canvas,
                        startAngle = -90f,
                        sweepAngle = 360f,
                        useCenter = false,
                        topLeft = Offset(inset, inset),
                        size = arcSize,
                        style = Stroke(width = sw, cap = StrokeCap.Round)
                    )
                    drawArc(
                        color = ringColor,
                        startAngle = -90f,
                        sweepAngle = (animPct / 100f) * 360f,
                        useCenter = false,
                        topLeft = Offset(inset, inset),
                        size = arcSize,
                        style = Stroke(width = sw, cap = StrokeCap.Round)
                    )
                }
                Icon(
                    imageVector = wirelessDeviceIcon(dev.kind),
                    contentDescription = dev.kind,
                    tint = ringColor,
                    modifier = Modifier.size(20.dp)
                )
            }
            Text(
                text = if (!dev.connected) "×" else "${dev.percent}%",
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
                color = ringColor
            )
            Text(
                text = dev.name,
                fontSize = 11.sp,
                color = OneColors.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun BatteryHistoryChart(
    samples: List<BatterySamplePoint>,
    accent: Color,
) {
    if (samples.size < 2) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(104.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(OneColors.Canvas)
                .border(1.dp, OneColors.BorderSubtle, RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "Collecting history readings… (${samples.size} sample${if (samples.size == 1) "" else "s"})",
                fontSize = 11.5.sp,
                color = OneColors.TextMuted
            )
        }
        return
    }

    val minPct = samples.minOf { it.pct }
    val maxPct = samples.maxOf { it.pct }
    val minTs = samples.first().ts
    val maxTs = samples.last().ts.coerceAtLeast(minTs + 1L)

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(116.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(OneColors.Canvas)
                .border(1.dp, OneColors.BorderSubtle, RoundedCornerShape(10.dp))
                .padding(horizontal = 10.dp, vertical = 10.dp)
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                // 0%, 50%, 100% guides
                listOf(0f, 0.5f, 1f).forEach { frac ->
                    val y = h * frac
                    drawLine(
                        color = OneColors.BorderSubtle.copy(alpha = 0.7f),
                        start = Offset(0f, y),
                        end = Offset(w, y),
                        strokeWidth = 1.dp.toPx()
                    )
                }

                val linePath = Path()
                val fillPath = Path()
                samples.forEachIndexed { idx, s ->
                    val x = ((s.ts - minTs).toFloat() / (maxTs - minTs).toFloat()).coerceIn(0f, 1f) * w
                    val y = h - (s.pct.toFloat() / 100f).coerceIn(0f, 1f) * h
                    if (idx == 0) {
                        linePath.moveTo(x, y)
                        fillPath.moveTo(x, h)
                        fillPath.lineTo(x, y)
                    } else {
                        linePath.lineTo(x, y)
                        fillPath.lineTo(x, y)
                    }
                    if (idx == samples.lastIndex) {
                        fillPath.lineTo(x, h)
                        fillPath.close()
                    }
                }

                drawPath(
                    path = fillPath,
                    brush = Brush.verticalGradient(
                        colors = listOf(accent.copy(alpha = 0.28f), accent.copy(alpha = 0.0f))
                    )
                )
                drawPath(
                    path = linePath,
                    color = accent,
                    style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                )

                // Latest reading dot
                val last = samples.last()
                val lx = w
                val ly = h - (last.pct.toFloat() / 100f).coerceIn(0f, 1f) * h
                drawCircle(color = accent, radius = 3.5.dp.toPx(), center = Offset(lx, ly))
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("Low $minPct%", fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = OneColors.TextMuted)
            Text("${samples.size} samples", fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = OneColors.TextMuted)
            Text("High $maxPct%", fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = OneColors.TextMuted)
        }
    }
}

@Composable
private fun WirelessDeviceDetailDialog(
    dev: WirelessBattery,
    defaultAlertThreshold: Int,
    color: Color,
    onDismiss: () -> Unit,
    onRename: (String) -> Unit,
    onSetThreshold: (Int) -> Unit,
    onToggleHidden: (Boolean) -> Unit,
    onClearHistory: () -> Unit,
) {
    var range by remember { mutableStateOf("24h") }
    var aliasText by remember(dev.key, dev.name) { mutableStateOf(dev.name) }
    val samples = when (range) {
        "7d" -> dev.history7d
        "30d" -> dev.history30d
        else -> dev.history24h
    }
    val dateFmt = remember { SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = OneColors.Surface,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                WirelessIconBadge(dev = dev, color = color, size = 38.dp)
                Column(Modifier.weight(1f)) {
                    Text(dev.name, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val meta = buildList {
                        if (dev.brand.isNotBlank()) add(dev.brand)
                        if (dev.via.isNotBlank()) add(dev.via)
                        if (dev.millivolts > 0) add("${dev.millivolts} mV")
                        dev.healthPercent?.let { add("Health $it%") }
                    }.joinToString(" · ")
                    if (meta.isNotEmpty()) {
                        Text(meta, fontSize = 11.5.sp, color = OneColors.TextSecondary)
                    }
                }
                Text(
                    text = "${dev.percent}%",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    color = color
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (dev.detail.isNotBlank()) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = OneColors.SurfaceHigh,
                        border = BorderStroke(1.dp, OneColors.BorderSubtle),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = dev.detail,
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                            color = OneColors.TextPrimary,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
                        )
                    }
                }

                // Drain & Runtime analytics strip
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        "Drain" to (dev.drainPerHour?.let { String.format(Locale.US, "%.1f%%/h", it) } ?: "—"),
                        "Time Left" to (dev.estHoursLeft?.let { formatDurationHoursShort(it) } ?: if (dev.charging) "Charging" else "—"),
                        "Full Run" to (dev.estFullHours?.let { formatDurationHoursShort(it) } ?: "—"),
                    ).forEach { (label, value) ->
                        Surface(
                            shape = RoundedCornerShape(9.dp),
                            color = OneColors.Canvas,
                            border = BorderStroke(1.dp, OneColors.BorderSubtle),
                            modifier = Modifier.weight(1f)
                        ) {
                            Column(
                                modifier = Modifier.padding(vertical = 8.dp, horizontal = 6.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(label, fontSize = 10.sp, color = OneColors.TextMuted)
                                Spacer(Modifier.height(2.dp))
                                Text(value, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace, color = OneColors.TextPrimary, maxLines = 1)
                            }
                        }
                    }
                }

                // History range selector + chart
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Battery History", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        listOf("24h", "7d", "30d").forEach { r ->
                            FilterChip(
                                selected = range == r,
                                onClick = { range = r },
                                label = { Text(r, fontSize = 11.sp) },
                                modifier = Modifier.height(28.dp)
                            )
                        }
                    }
                }
                BatteryHistoryChart(samples = samples, accent = color)

                // Recent charging sessions
                if (dev.chargeSessions.isNotEmpty()) {
                    Text("Recent Charging Sessions", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        dev.chargeSessions.take(4).forEach { cs ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(OneColors.Canvas)
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "${cs.startPct}% → ${cs.endPct}%${if (cs.completed) " ✓" else ""}",
                                    fontSize = 11.5.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = if (cs.completed) OneColors.Success else OneColors.TextPrimary
                                )
                                Text(
                                    text = "${cs.durationMin}m · ${dateFmt.format(Date(cs.endTs * 1000L))}",
                                    fontSize = 10.5.sp,
                                    color = OneColors.TextMuted
                                )
                            }
                        }
                    }
                }

                // Custom alias rename
                Text("Custom Name", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = aliasText,
                        onValueChange = { aliasText = it.take(32) },
                        singleLine = true,
                        placeholder = { Text(dev.rawName, fontSize = 12.sp) },
                        modifier = Modifier.weight(1f)
                    )
                    FilledTonalButton(
                        onClick = { onRename(aliasText.trim()) },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                    ) {
                        Text("Save", fontSize = 12.sp)
                    }
                }
                if (dev.name != dev.rawName) {
                    TextButton(
                        onClick = {
                            aliasText = dev.rawName
                            onRename("")
                        },
                        contentPadding = PaddingValues(0.dp)
                    ) {
                        Text("Reset to '${dev.rawName}'", fontSize = 11.5.sp, color = OneColors.TextSecondary)
                    }
                }

                // Per-device alert threshold
                Text("Low-Battery Phone Alert", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(
                        -1 to "Default ($defaultAlertThreshold%)",
                        0 to "Off",
                        10 to "10%",
                        15 to "15%",
                        20 to "20%",
                        30 to "30%",
                    ).forEach { (valInt, label) ->
                        FilterChip(
                            selected = dev.alertThreshold == valInt,
                            onClick = { onSetThreshold(valInt) },
                            label = { Text(label, fontSize = 11.sp) }
                        )
                    }
                }

                // Hide & Clear actions
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    TextButton(onClick = { onToggleHidden(!dev.hidden) }) {
                        Text(if (dev.hidden) "Unhide Device" else "Hide Device", fontSize = 12.sp, color = OneColors.TextSecondary)
                    }
                    TextButton(onClick = onClearHistory) {
                        Text("Clear History", fontSize = 12.sp, color = OneColors.Danger)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Done") }
        }
    )
}

@Composable
private fun WirelessSettingsDialog(
    displayStyle: String,
    useBrandColors: Boolean,
    dimSleeping: Boolean,
    showDisconnected: Boolean,
    alertSettings: WirelessAlertSettings,
    hiddenDevices: List<WirelessBattery>,
    onDismiss: () -> Unit,
    onStyleChange: (String) -> Unit,
    onBrandColorsChange: (Boolean) -> Unit,
    onDimSleepingChange: (Boolean) -> Unit,
    onShowDisconnectedChange: (Boolean) -> Unit,
    onAlertSettingsChange: (defaultThreshold: Int, warn105: Boolean, notifyFull: Boolean) -> Unit,
    onUnhide: (String) -> Unit,
    onClearAllHistory: () -> Unit,
) {
    var defThresh by remember(alertSettings) { mutableIntStateOf(alertSettings.defaultThreshold) }
    var warn105 by remember(alertSettings) { mutableStateOf(alertSettings.warn10And5) }
    var notifyFull by remember(alertSettings) { mutableStateOf(alertSettings.notifyFull) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = OneColors.Surface,
        title = {
            Text("Wireless Devices Settings", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Display Style", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("list" to "Detailed", "compact" to "Compact", "rings" to "Rings").forEach { (id, label) ->
                        FilterChip(
                            selected = displayStyle == id,
                            onClick = { onStyleChange(id) },
                            label = { Text(label, fontSize = 11.5.sp) }
                        )
                    }
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Brand Colors (Razer, Logi, Xbox…)", fontSize = 12.5.sp, color = OneColors.TextPrimary, modifier = Modifier.weight(1f))
                    Switch(checked = useBrandColors, onCheckedChange = onBrandColorsChange)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Dim sleeping devices", fontSize = 12.5.sp, color = OneColors.TextPrimary, modifier = Modifier.weight(1f))
                    Switch(checked = dimSleeping, onCheckedChange = onDimSleepingChange)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Show disconnected devices", fontSize = 12.5.sp, color = OneColors.TextPrimary, modifier = Modifier.weight(1f))
                    Switch(checked = showDisconnected, onCheckedChange = onShowDisconnectedChange)
                }

                HorizontalDivider(color = OneColors.BorderSubtle)
                Text("Smart Battery Phone Alerts", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(0, 10, 15, 20, 25, 30, 40).forEach { pct ->
                        FilterChip(
                            selected = defThresh == pct,
                            onClick = {
                                defThresh = pct
                                onAlertSettingsChange(pct, warn105, notifyFull)
                            },
                            label = { Text(if (pct == 0) "Off" else "$pct%", fontSize = 11.sp) }
                        )
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Warn again at 10% & 5%", fontSize = 12.5.sp, color = OneColors.TextPrimary, modifier = Modifier.weight(1f))
                    Switch(
                        checked = warn105,
                        onCheckedChange = {
                            warn105 = it
                            onAlertSettingsChange(defThresh, it, notifyFull)
                        }
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Notify when fully charged", fontSize = 12.5.sp, color = OneColors.TextPrimary, modifier = Modifier.weight(1f))
                    Switch(
                        checked = notifyFull,
                        onCheckedChange = {
                            notifyFull = it
                            onAlertSettingsChange(defThresh, warn105, it)
                        }
                    )
                }

                if (hiddenDevices.isNotEmpty()) {
                    HorizontalDivider(color = OneColors.BorderSubtle)
                    Text("Hidden Devices (${hiddenDevices.size})", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                    hiddenDevices.forEach { d ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(d.name, fontSize = 12.sp, color = OneColors.TextSecondary, modifier = Modifier.weight(1f))
                            TextButton(onClick = { onUnhide(d.key) }) { Text("Show", fontSize = 11.5.sp) }
                        }
                    }
                }

                HorizontalDivider(color = OneColors.BorderSubtle)
                TextButton(onClick = onClearAllHistory) {
                    Text("Clear All Battery History", fontSize = 12.sp, color = OneColors.Danger)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Done") }
        }
    )
}
