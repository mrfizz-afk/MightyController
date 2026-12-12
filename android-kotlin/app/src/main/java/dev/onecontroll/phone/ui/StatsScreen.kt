package dev.onecontroll.phone.ui

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.view.WindowManager
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.Fullscreen
import androidx.compose.material.icons.outlined.FullscreenExit
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.onecontroll.phone.net.DiskStatItem
import dev.onecontroll.phone.net.OneControllClient
import dev.onecontroll.phone.net.SystemStats
import dev.onecontroll.phone.theme.OneColors

private fun loadColorForPercent(pct: Float): Color = when {
    pct >= 85f -> OneColors.Danger
    pct >= 68f -> OneColors.Warning
    else -> OneColors.Accent
}

private fun tempColor(tempC: Float): Color = when {
    tempC >= 82f -> OneColors.Danger
    tempC >= 70f -> OneColors.Warning
    else -> OneColors.Accent
}

private fun formatSpeed(kbps: Float): String = when {
    kbps >= 1024f -> String.format("%.2f MB/s", kbps / 1024f)
    kbps >= 10f -> String.format("%.0f KB/s", kbps)
    else -> String.format("%.1f KB/s", kbps)
}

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

    var showCustomize by remember { mutableStateOf(false) }
    var showCpu by remember { mutableStateOf(prefs.getBoolean("show_cpu", true)) }
    var showRam by remember { mutableStateOf(prefs.getBoolean("show_ram", true)) }
    var showGpu by remember { mutableStateOf(prefs.getBoolean("show_gpu", true)) }
    var showVram by remember { mutableStateOf(prefs.getBoolean("show_vram", true)) }
    var showTemp by remember { mutableStateOf(prefs.getBoolean("show_temp", true)) }
    var showDisk by remember { mutableStateOf(prefs.getBoolean("show_disk", true)) }
    var showNet by remember { mutableStateOf(prefs.getBoolean("show_net", true)) }
    var intervalMs by remember { mutableLongStateOf(prefs.getLong("interval_ms", 1000L)) }
    var selectedDiskMount by remember { mutableStateOf(prefs.getString("selected_disk", "") ?: "") }
    var diskMenuExpanded by remember { mutableStateOf(false) }

    fun savePref(key: String, value: Boolean) = prefs.edit().putBoolean(key, value).apply()

    val activeDisk: DiskStatItem? = remember(stats.disks, selectedDiskMount) {
        stats.disks.find { it.mount == selectedDiskMount } ?: stats.disks.firstOrNull()
    }

    // Keep live telemetry streaming while connected once user visits Stats
    LaunchedEffect(connected, intervalMs) {
        if (connected) {
            client.setStatsStream(true, intervalMs)
        }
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
            stats = stats,
            activeDisk = activeDisk,
            connected = connected,
            showCpu = showCpu,
            showRam = showRam,
            showGpu = showGpu,
            showVram = showVram,
            showTemp = showTemp,
            showDisk = showDisk,
            showNet = showNet,
            onExitFullscreen = { onToggleFullscreen(false) }
        )
        return
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Header + Customize + Portrait Dock Fullscreen button
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text("PC System Stats", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                Text(
                    if (connected) "Live telemetry (${intervalMs / 1000.0}s)" else "Connect to PC to view live stats",
                    fontSize = 12.sp,
                    color = OneColors.TextSecondary
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilledTonalIconButton(onClick = { showCustomize = !showCustomize }) {
                    Icon(Icons.Outlined.Tune, contentDescription = "Customize")
                }
                Button(
                    onClick = { onToggleFullscreen(true) },
                    shape = CircleShape,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
                    modifier = Modifier.height(40.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = OneColors.Accent, contentColor = OneColors.TextOnAccent)
                ) {
                    Icon(Icons.Outlined.Fullscreen, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Dock", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }

        // Customization panel
        if (showCustomize) {
            TonalCard {
                Text("Visible metrics", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    FilterChip(selected = showCpu, onClick = { showCpu = !showCpu; savePref("show_cpu", showCpu) }, label = { Text("CPU") })
                    FilterChip(selected = showRam, onClick = { showRam = !showRam; savePref("show_ram", showRam) }, label = { Text("RAM") })
                    FilterChip(selected = showGpu, onClick = { showGpu = !showGpu; savePref("show_gpu", showGpu) }, label = { Text("GPU") })
                    FilterChip(selected = showVram, onClick = { showVram = !showVram; savePref("show_vram", showVram) }, label = { Text("VRAM") })
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    FilterChip(selected = showNet, onClick = { showNet = !showNet; savePref("show_net", showNet) }, label = { Text("Network") })
                    FilterChip(selected = showTemp, onClick = { showTemp = !showTemp; savePref("show_temp", showTemp) }, label = { Text("Temp") })
                    FilterChip(selected = showDisk, onClick = { showDisk = !showDisk; savePref("show_disk", showDisk) }, label = { Text("Disks") })
                }
                Text("Refresh rate", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = OneColors.TextSecondary)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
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
            }
        }

        // Live Metric Cards
        if (showCpu) {
            MetricBarCard(
                title = "CPU",
                subtitle = stats.cpuName,
                valueLabel = "${stats.cpuPercent.toInt()}%",
                detail = stats.cpuTempC?.let { "${it.toInt()}°C" } ?: "",
                percent = stats.cpuPercent
            )
        }
        if (showRam) {
            MetricBarCard(
                title = "RAM Memory",
                subtitle = String.format("%.1f / %.1f GB", stats.ramUsedGb, stats.ramTotalGb),
                valueLabel = "${stats.ramPercent.toInt()}%",
                detail = "",
                percent = stats.ramPercent
            )
        }
        if (showGpu) {
            MetricBarCard(
                title = "GPU",
                subtitle = stats.gpuName,
                valueLabel = "${stats.gpuPercent.toInt()}%",
                detail = stats.gpuTempC?.let { "${it.toInt()}°C" } ?: "",
                percent = stats.gpuPercent
            )
        }
        if (showVram) {
            MetricBarCard(
                title = "GPU VRAM",
                subtitle = "${stats.vramUsedMb} / ${stats.vramTotalMb} MB",
                valueLabel = "${stats.vramPercent.toInt()}%",
                detail = "",
                percent = stats.vramPercent
            )
        }
        if (showNet) {
            NetworkSpeedCard(stats.netDownKbps, stats.netUpKbps)
        }
        if (showDisk) {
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
                                onClick = { diskMenuExpanded = true },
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
                                onDismissRequest = { diskMenuExpanded = false },
                                modifier = Modifier.background(OneColors.SurfaceHigh)
                            ) {
                                stats.disks.forEach { disk ->
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                "${disk.name} — ${String.format("%.0f/%.0f GB", disk.usedGb, disk.totalGb)} (${disk.percent.toInt()}%)",
                                                color = OneColors.TextPrimary,
                                                fontSize = 13.sp
                                            )
                                        },
                                        onClick = {
                                            selectedDiskMount = disk.mount
                                            prefs.edit().putString("selected_disk", disk.mount).apply()
                                            diskMenuExpanded = false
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
                val dColor = loadColorForPercent(dPct)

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
                    modifier = Modifier.fillMaxWidth().height(8.dp).clip(CircleShape),
                    color = dColor,
                    trackColor = OneColors.Canvas,
                )
            }
        }
        if (showTemp) {
            TonalCard {
                Text("Temperatures", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    TempBadge("CPU Temp", stats.cpuTempC, Modifier.weight(1f))
                    TempBadge("GPU Temp", stats.gpuTempC, Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun NetworkSpeedCard(downKbps: Float, upKbps: Float) {
    TonalCard {
        Text("Network Speed", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = OneColors.Canvas,
                border = BorderStroke(1.dp, OneColors.BorderSubtle),
                modifier = Modifier.weight(1f)
            ) {
                Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Download ↓", fontSize = 12.sp, color = OneColors.TextMuted)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        formatSpeed(downKbps),
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        color = OneColors.Accent
                    )
                }
            }
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = OneColors.Canvas,
                border = BorderStroke(1.dp, OneColors.BorderSubtle),
                modifier = Modifier.weight(1f)
            ) {
                Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Upload ↑", fontSize = 12.sp, color = OneColors.TextMuted)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        formatSpeed(upKbps),
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        color = OneColors.TextPrimary
                    )
                }
            }
        }
    }
}

@Composable
private fun MetricBarCard(title: String, subtitle: String, valueLabel: String, detail: String, percent: Float) {
    val animPct by animateFloatAsState(targetValue = (percent / 100f).coerceIn(0f, 1f), animationSpec = tween(250), label = title)
    val barColor = loadColorForPercent(percent)

    TonalCard {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(end = 8.dp)) {
                Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                Text(subtitle, fontSize = 12.sp, color = OneColors.TextMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (detail.isNotEmpty()) {
                    Text(detail, fontSize = 13.sp, fontFamily = FontFamily.Monospace, color = OneColors.TextSecondary)
                }
                Text(valueLabel, fontSize = 18.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, color = barColor)
            }
        }
        LinearProgressIndicator(
            progress = { animPct },
            modifier = Modifier.fillMaxWidth().height(8.dp).clip(CircleShape),
            color = barColor,
            trackColor = OneColors.Canvas,
        )
    }
}

@Composable
private fun TempBadge(label: String, tempC: Float?, modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = OneColors.Canvas,
        border = BorderStroke(1.dp, OneColors.BorderSubtle),
        modifier = modifier
    ) {
        Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(label, fontSize = 12.sp, color = OneColors.TextMuted)
            Spacer(Modifier.height(4.dp))
            Text(
                text = tempC?.let { "${it.toInt()}°C" } ?: "—",
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
                color = tempC?.let { tempColor(it) } ?: OneColors.TextMuted
            )
        }
    }
}

private data class PieMetric(val label: String, val percent: Float, val sublabel: String)

/**
 * Dedicated Horizontal (Landscape) Telemetry Dock:
 * - Top compact telemetry strip: Live status + CPU/GPU Temps + Live Download/Upload + Exit
 * - Main horizontal row: All enabled Donut/Pie Charts (CPU, GPU, RAM, VRAM, Disk) side-by-side!
 */
@Composable
private fun LandscapeDockView(
    stats: SystemStats,
    activeDisk: DiskStatItem?,
    connected: Boolean,
    showCpu: Boolean,
    showRam: Boolean,
    showGpu: Boolean,
    showVram: Boolean,
    showTemp: Boolean,
    showDisk: Boolean,
    showNet: Boolean,
    onExitFullscreen: () -> Unit,
) {
    val allPies = buildList {
        if (showCpu) add(PieMetric("CPU", stats.cpuPercent, stats.cpuTempC?.let { "${it.toInt()}°C" } ?: "Load"))
        if (showGpu) add(PieMetric("GPU", stats.gpuPercent, stats.gpuTempC?.let { "${it.toInt()}°C" } ?: "Load"))
        if (showRam) add(PieMetric("RAM", stats.ramPercent, String.format("%.1f/%.0fG", stats.ramUsedGb, stats.ramTotalGb)))
        if (showVram) add(PieMetric("VRAM", stats.vramPercent, "${stats.vramUsedMb}/${stats.vramTotalMb}M"))
        if (showDisk) {
            val mount = activeDisk?.mount?.trimEnd('\\') ?: "C:"
            val u = activeDisk?.usedGb ?: stats.diskUsedGb
            val t = activeDisk?.totalGb ?: stats.diskTotalGb
            val p = activeDisk?.percent ?: stats.diskPercent
            add(PieMetric("Disk $mount", p, String.format("%.0f/%.0fG", u, t)))
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(OneColors.Canvas)
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Sleek horizontal top bar: brand + live temps + live network speeds + Exit
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    modifier = Modifier
                        .size(9.dp)
                        .clip(CircleShape)
                        .background(if (connected) OneColors.Success else OneColors.Warning)
                )
                Text("OneControll Dock", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = OneColors.TextPrimary)
            }

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                if (showTemp) {
                    Text(
                        text = "CPU ${stats.cpuTempC?.let { "${it.toInt()}°C" } ?: "—"}  ·  GPU ${stats.gpuTempC?.let { "${it.toInt()}°C" } ?: "—"}",
                        fontSize = 13.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        color = OneColors.TextSecondary
                    )
                }
                if (showNet) {
                    Text(
                        text = "↓ ${formatSpeed(stats.netDownKbps)}   ↑ ${formatSpeed(stats.netUpKbps)}",
                        fontSize = 13.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        color = OneColors.Accent
                    )
                }
            }

            FilledTonalButton(
                onClick = onExitFullscreen,
                shape = CircleShape,
                modifier = Modifier.height(34.dp),
                contentPadding = PaddingValues(horizontal = 12.dp)
            ) {
                Icon(Icons.Outlined.FullscreenExit, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Exit", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        // Main Horizontal Row of Donut/Pie Charts filling the widescreen dock!
        if (allPies.isNotEmpty()) {
            val ringSize = if (allPies.size <= 3) 128.dp else if (allPies.size == 4) 108.dp else 94.dp
            val strokeW = if (allPies.size <= 3) 14.dp else 11.dp
            val fontSz = if (allPies.size <= 3) 24 else 19
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().weight(1f)
            ) {
                allPies.forEach { item ->
                    PieChartTile(
                        metric = item,
                        ringSize = ringSize,
                        strokeWidth = strokeW,
                        valueFontSize = fontSz,
                        modifier = Modifier.weight(1f).fillMaxHeight()
                    )
                }
            }
        }
    }
}

@Composable
private fun PieChartTile(
    metric: PieMetric,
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
    val sliceColor = loadColorForPercent(metric.percent)

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = OneColors.Surface,
        border = BorderStroke(1.dp, OneColors.BorderSubtle),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(metric.label, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary, maxLines = 1)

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
