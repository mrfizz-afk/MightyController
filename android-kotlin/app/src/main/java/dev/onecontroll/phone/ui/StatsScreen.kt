package dev.onecontroll.phone.ui

import android.content.Context
import android.content.res.Configuration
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
    var intervalMs by remember { mutableLongStateOf(prefs.getLong("interval_ms", 1000L)) }

    fun savePref(key: String, value: Boolean) = prefs.edit().putBoolean(key, value).apply()

    // Stream live telemetry only while Stats tab is open
    LaunchedEffect(connected, intervalMs) {
        if (connected) {
            client.setStatsStream(true, intervalMs)
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            client.setStatsStream(false)
            if (fullscreen) onToggleFullscreen(false)
        }
    }

    if (fullscreen) {
        FullscreenPieStatsView(
            stats = stats,
            connected = connected,
            showCpu = showCpu,
            showRam = showRam,
            showGpu = showGpu,
            showVram = showVram,
            showTemp = showTemp,
            showDisk = showDisk,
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
        // Header + Customize + Fullscreen Pie Charts button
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
                    Text("Fullscreen", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }

        // Customization panel (inline, persisted)
        if (showCustomize) {
            TonalCard {
                Text("Visible metrics", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    FilterChip(selected = showCpu, onClick = { showCpu = !showCpu; savePref("show_cpu", showCpu) }, label = { Text("CPU") })
                    FilterChip(selected = showRam, onClick = { showRam = !showRam; savePref("show_ram", showRam) }, label = { Text("RAM") })
                    FilterChip(selected = showGpu, onClick = { showGpu = !showGpu; savePref("show_gpu", showGpu) }, label = { Text("GPU") })
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    FilterChip(selected = showVram, onClick = { showVram = !showVram; savePref("show_vram", showVram) }, label = { Text("VRAM") })
                    FilterChip(selected = showTemp, onClick = { showTemp = !showTemp; savePref("show_temp", showTemp) }, label = { Text("Temp") })
                    FilterChip(selected = showDisk, onClick = { showDisk = !showDisk; savePref("show_disk", showDisk) }, label = { Text("Disk") })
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
        if (showDisk) {
            MetricBarCard(
                title = "Primary Disk (C:)",
                subtitle = String.format("%.0f / %.0f GB", stats.diskUsedGb, stats.diskTotalGb),
                valueLabel = "${stats.diskPercent.toInt()}%",
                detail = "",
                percent = stats.diskPercent
            )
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
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
                color = tempC?.let { tempColor(it) } ?: OneColors.TextMuted
            )
        }
    }
}

private data class PieMetric(val label: String, val percent: Float, val sublabel: String)

@Composable
private fun FullscreenPieStatsView(
    stats: SystemStats,
    connected: Boolean,
    showCpu: Boolean,
    showRam: Boolean,
    showGpu: Boolean,
    showVram: Boolean,
    showTemp: Boolean,
    showDisk: Boolean,
    onExitFullscreen: () -> Unit,
) {
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val columns = if (isLandscape) 3 else 2

    val pies = buildList {
        if (showCpu) add(PieMetric("CPU", stats.cpuPercent, stats.cpuTempC?.let { "${it.toInt()}°C" } ?: "Load"))
        if (showRam) add(PieMetric("RAM", stats.ramPercent, String.format("%.1f/%.0f GB", stats.ramUsedGb, stats.ramTotalGb)))
        if (showGpu) add(PieMetric("GPU", stats.gpuPercent, stats.gpuTempC?.let { "${it.toInt()}°C" } ?: "Load"))
        if (showVram) add(PieMetric("VRAM", stats.vramPercent, "${stats.vramUsedMb}/${stats.vramTotalMb} MB"))
        if (showDisk) add(PieMetric("Disk C:", stats.diskPercent, String.format("%.0f/%.0f GB", stats.diskUsedGb, stats.diskTotalGb)))
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(OneColors.Canvas)
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(16.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text("OneControll Telemetry", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = OneColors.TextPrimary)
                    Text(if (connected) "Live PC Monitor" else "Disconnected", fontSize = 12.sp, color = if (connected) OneColors.Accent else OneColors.Warning)
                }
                FilledTonalButton(
                    onClick = onExitFullscreen,
                    shape = CircleShape,
                    modifier = Modifier.height(40.dp)
                ) {
                    Icon(Icons.Outlined.FullscreenExit, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Exit", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }

            // Responsive Pie / Donut Chart Grid
            pies.chunked(columns).forEach { rowItems ->
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    rowItems.forEach { item ->
                        PieChartTile(item, Modifier.weight(1f))
                    }
                    repeat(columns - rowItems.size) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }

            if (showTemp) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                    TempBadge("CPU Temp", stats.cpuTempC, Modifier.weight(1f))
                    TempBadge("GPU Temp", stats.gpuTempC, Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun PieChartTile(metric: PieMetric, modifier: Modifier = Modifier) {
    val sweep by animateFloatAsState(
        targetValue = (metric.percent.coerceIn(0f, 100f) / 100f) * 360f,
        animationSpec = tween(280),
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
            modifier = Modifier.padding(14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(metric.label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)

            Box(modifier = Modifier.size(112.dp), contentAlignment = Alignment.Center) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val strokeW = 14.dp.toPx()
                    val pad = strokeW / 2f
                    val arcSize = Size(size.width - strokeW, size.height - strokeW)
                    val topLeft = Offset(pad, pad)
                    // Background track ring
                    drawArc(
                        color = OneColors.Canvas,
                        startAngle = 0f,
                        sweepAngle = 360f,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = strokeW, cap = StrokeCap.Round)
                    )
                    // Active pie/donut slice
                    drawArc(
                        color = sliceColor,
                        startAngle = -90f,
                        sweepAngle = sweep,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = strokeW, cap = StrokeCap.Round)
                    )
                }
                Text(
                    text = "${metric.percent.toInt()}%",
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    color = OneColors.TextPrimary
                )
            }

            Text(
                text = metric.sublabel,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                color = OneColors.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
