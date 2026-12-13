package dev.onecontroll.phone.ui

import android.Manifest
import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.util.Size
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.DesktopWindows
import androidx.compose.material.icons.outlined.Fullscreen
import androidx.compose.material.icons.outlined.FullscreenExit
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.onecontroll.phone.media.CameraFrameEncoder
import dev.onecontroll.phone.media.PhoneMicStreamer
import dev.onecontroll.phone.net.OneControllClient
import dev.onecontroll.phone.service.OneControllSession
import dev.onecontroll.phone.theme.OneColors
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScreenScreen(
    client: OneControllClient,
    fullscreen: Boolean = false,
    onToggleFullscreen: (Boolean) -> Unit = {},
    monitorIndex: Int = 0,
    onMonitorIndexChange: (Int) -> Unit = {},
) {
    val context = LocalContext.current
    val connected by client.connected.collectAsState()
    val streaming by client.streaming.collectAsState()
    val streamFps by client.streamFps.collectAsState()
    val frame by client.screenFrame.collectAsState()
    val monitorCount by client.monitorCount.collectAsState()
    val desktop2 by client.desktop2State.collectAsState()
    val remoteWindows by client.remoteWindows.collectAsState()

    // Default to 60 FPS + 854px Ultra-Low-Latency preset for crisp, lag-free response
    var targetFps by remember { mutableIntStateOf(60) }
    var maxWidth by remember { mutableIntStateOf(854) }
    // Trackpad mode = precision relative cursor on Desktop 1; Desktop 2 is always isolated direct touch
    var trackpadMode by remember { mutableStateOf(true) }
    var zoomScale by remember { mutableFloatStateOf(1f) }
    var panOffset by remember { mutableStateOf(Offset.Zero) }
    var showKeyboardBar by remember { mutableStateOf(false) }
    var showWindowsSheet by remember { mutableStateOf(false) }
    var showFullscreenHud by remember { mutableStateOf(false) }
    var launchAppText by remember { mutableStateOf("") }
    var quickText by remember { mutableStateOf("") }
    var boxSize by remember { mutableStateOf(IntSize.Zero) }
    var enablingDesktop2 by remember { mutableStateOf(false) }

    fun qualityForWidth(w: Int): Int = when {
        w <= 854 -> 44
        w <= 960 -> 50
        w <= 1280 -> 54
        else -> 46 // 1080p: crisp text while keeping frame size compact for 60 FPS
    }

    fun presetLabel(w: Int): String = when {
        w <= 854 -> "Ultra"
        w <= 960 -> "Fast"
        w <= 1280 -> "720p"
        else -> "1080p"
    }

    fun nextPresetWidth(w: Int): Int = when {
        w <= 854 -> 960
        w <= 960 -> 1280
        w <= 1280 -> 1920
        else -> 854
    }

    // Handle Android Back button/gesture to cleanly exit landscape fullscreen
    BackHandler(enabled = fullscreen) {
        onToggleFullscreen(false)
    }

    // Landscape orientation, immersive sticky system bars, and Keep Screen Awake while streaming/fullscreen
    DisposableEffect(fullscreen, streaming) {
        val activity = context as? Activity
        val window = activity?.window
        if (window != null) {
            if (fullscreen || streaming) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            if (fullscreen) {
                activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsetsCompat.Type.systemBars())
            } else {
                activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                controller.show(WindowInsetsCompat.Type.systemBars())
            }
        }
        onDispose {
            val w = activity?.window
            if (w != null) {
                w.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                if (fullscreen) {
                    activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    WindowCompat.getInsetsController(w, w.decorView)
                        .show(WindowInsetsCompat.Type.systemBars())
                }
            }
        }
    }

    // Desktop 2 always uses direct isolated pixel touch so phone input NEVER lands on Desktop 1
    val effectiveTrackpad = if (monitorIndex == 1) false else trackpadMode

    // Auto-start Desktop 2 stream once virtual display comes online after tapping Enable
    LaunchedEffect(desktop2.monitorCount, desktop2.virtualActive) {
        if (enablingDesktop2 && desktop2.monitorCount >= 2) {
            enablingDesktop2 = false
            onMonitorIndexChange(1)
            client.setScreenShare(true, targetFps, qualityForWidth(maxWidth), maxWidth, 1)
        }
    }

    // Reset enabling spinner if the PC reports an error
    LaunchedEffect(Unit) {
        client.toasts.collect {
            if (enablingDesktop2 && desktop2.monitorCount < 2) {
                enablingDesktop2 = false
            }
        }
    }

    LaunchedEffect(connected) {
        if (connected) client.requestDesktop2Status()
    }

    fun resetZoom() {
        zoomScale = 1f
        panOffset = Offset.Zero
    }

    // Invert pinch-zoom + pan before mapping to normalized [0..1, 0..1] PC monitor coordinates
    fun mapToNormalized(offset: Offset): Pair<Float, Float>? {
        val bmp = frame ?: return null
        if (boxSize.width <= 0 || boxSize.height <= 0) return null
        val vw = boxSize.width.toFloat()
        val vh = boxSize.height.toFloat()
        val cx = vw / 2f
        val cy = vh / 2f
        val unzoomedX = (offset.x - cx - panOffset.x) / zoomScale + cx
        val unzoomedY = (offset.y - cy - panOffset.y) / zoomScale + cy

        val bw = bmp.width.toFloat()
        val bh = bmp.height.toFloat()
        val fitScale = minOf(vw / bw, vh / bh)
        val drawnW = bw * fitScale
        val drawnH = bh * fitScale
        val left = (vw - drawnW) / 2f
        val top = (vh - drawnH) / 2f
        val nx = ((unzoomedX - left) / drawnW).coerceIn(0f, 1f)
        val ny = ((unzoomedY - top) / drawnH).coerceIn(0f, 1f)
        return nx to ny
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(if (fullscreen) androidx.compose.ui.graphics.Color(0xFF06080B) else OneColors.Canvas)
            .padding(
                horizontal = if (fullscreen) 0.dp else 12.dp,
                vertical = if (fullscreen) 0.dp else 10.dp
            ),
        verticalArrangement = Arrangement.spacedBy(if (fullscreen) 0.dp else 10.dp)
    ) {
        // Top Material 3 Segmented Display Switcher (hidden in Landscape Fullscreen)
        if (!fullscreen) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                SingleChoiceSegmentedButtonRow(modifier = Modifier.weight(1f).height(48.dp)) {
                    SegmentedButton(
                        selected = monitorIndex == 0,
                        onClick = {
                            enablingDesktop2 = false
                            onMonitorIndexChange(0)
                            resetZoom()
                            if (streaming) client.setScreenShare(true, targetFps, qualityForWidth(maxWidth), maxWidth, 0)
                        },
                        shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                        colors = SegmentedButtonDefaults.colors(
                            activeContainerColor = OneColors.AccentContainer,
                            activeContentColor = OneColors.Accent,
                            activeBorderColor = OneColors.AccentBorder,
                            inactiveContainerColor = OneColors.Surface,
                            inactiveContentColor = OneColors.TextMuted,
                            inactiveBorderColor = OneColors.BorderSubtle,
                        ),
                        label = { Text("Desktop 1", fontSize = 13.sp, fontWeight = FontWeight.Medium) }
                    )
                    SegmentedButton(
                        selected = monitorIndex == 1,
                        onClick = {
                            onMonitorIndexChange(1)
                            resetZoom()
                            client.requestDesktop2Status()
                            if (monitorCount >= 2) {
                                if (streaming) {
                                    client.setScreenShare(true, targetFps, qualityForWidth(maxWidth), maxWidth, 1)
                                }
                            } else {
                                if (streaming) {
                                    client.setScreenShare(false, targetFps, qualityForWidth(maxWidth), maxWidth, 0)
                                }
                                if (connected && desktop2.driverInstalled && !enablingDesktop2) {
                                    enablingDesktop2 = true
                                    client.setDesktop2(true)
                                }
                            }
                        },
                        shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                        colors = SegmentedButtonDefaults.colors(
                            activeContainerColor = OneColors.AccentContainer,
                            activeContentColor = OneColors.Accent,
                            activeBorderColor = OneColors.AccentBorder,
                            inactiveContainerColor = OneColors.Surface,
                            inactiveContentColor = OneColors.TextMuted,
                            inactiveBorderColor = OneColors.BorderSubtle,
                        ),
                        label = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                if (desktop2.virtualActive) {
                                    Box(
                                        modifier = Modifier
                                            .size(7.dp)
                                            .clip(CircleShape)
                                            .background(OneColors.Accent)
                                    )
                                }
                                Text("Desktop 2", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                            }
                        }
                    )
                }
                FilledTonalIconButton(
                    onClick = {
                        if (connected && !streaming) {
                            if (monitorIndex == 1 && monitorCount < 2 && desktop2.driverInstalled) {
                                enablingDesktop2 = true
                                client.setDesktop2(true)
                            } else {
                                client.setScreenShare(true, targetFps, qualityForWidth(maxWidth), maxWidth, monitorIndex)
                            }
                        }
                        onToggleFullscreen(true)
                    },
                    enabled = connected,
                    modifier = Modifier.size(48.dp),
                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = OneColors.SurfaceHigh,
                        contentColor = OneColors.Accent
                    )
                ) {
                    Icon(
                        Icons.Outlined.Fullscreen,
                        contentDescription = "Landscape Fullscreen",
                        modifier = Modifier.size(22.dp)
                    )
                }
                if (desktop2.virtualActive) {
                    FilledTonalIconButton(
                        onClick = {
                            enablingDesktop2 = false
                            onMonitorIndexChange(0)
                            resetZoom()
                            client.setDesktop2(false)
                        },
                        modifier = Modifier.size(48.dp),
                        colors = IconButtonDefaults.filledTonalIconButtonColors(
                            containerColor = OneColors.DangerBg,
                            contentColor = OneColors.Danger
                        )
                    ) {
                        Icon(
                            Icons.Outlined.PowerSettingsNew,
                            contentDescription = "Disable Desktop 2",
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }
        }

        // Live PC Screen with Pinch-to-Zoom (1x-4x), Pan, 2nd Extended Monitor Support & Isolated Desktop 2 Touch
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(if (fullscreen) 0.dp else 14.dp))
                .background(androidx.compose.ui.graphics.Color(0xFF06080B))
                .then(
                    if (fullscreen) Modifier
                    else Modifier.border(
                        1.dp,
                        if (streaming) OneColors.AccentBorder else OneColors.BorderSubtle,
                        RoundedCornerShape(14.dp)
                    )
                )
                .onSizeChanged { boxSize = it }
                .pointerInput(connected, streaming, effectiveTrackpad, boxSize) {
                    if (!connected || !streaming) return@pointerInput
                    var lastTapMs = 0L
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val downTime = System.currentTimeMillis()
                        var totalMoved = 0f
                        var prevX = down.position.x
                        var prevY = down.position.y
                        var wasMultiTouch = false
                        var touchDragging = false

                        while (true) {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.filter { it.pressed }
                            if (pressed.isEmpty()) {
                                val elapsed = System.currentTimeMillis() - downTime
                                if (touchDragging) {
                                    mapToNormalized(Offset(prevX, prevY))?.let { (nx, ny) ->
                                        client.mouseUpAbs(nx, ny, "left")
                                    }
                                } else if (!wasMultiTouch && totalMoved < 14f) {
                                    if (effectiveTrackpad) {
                                        if (elapsed > 450) {
                                            client.mouseClick("right", false)
                                        } else if (System.currentTimeMillis() - lastTapMs < 280) {
                                            client.mouseClick("left", true)
                                            lastTapMs = 0L
                                        } else {
                                            client.mouseClick("left", false)
                                            lastTapMs = System.currentTimeMillis()
                                        }
                                    } else {
                                        mapToNormalized(down.position)?.let { (nx, ny) ->
                                            if (elapsed > 450) {
                                                client.mouseTapAbs(nx, ny, "right", false)
                                            } else if (System.currentTimeMillis() - lastTapMs < 280) {
                                                client.mouseTapAbs(nx, ny, "left", true)
                                                lastTapMs = 0L
                                            } else {
                                                client.mouseTapAbs(nx, ny, "left", false)
                                                lastTapMs = System.currentTimeMillis()
                                            }
                                        }
                                    }
                                }
                                break
                            }
                            if (pressed.size >= 2) {
                                wasMultiTouch = true
                                val zoomChange = event.calculateZoom()
                                val panChange = event.calculatePan()
                                val newScale = (zoomScale * zoomChange).coerceIn(1f, 4f)
                                if (abs(zoomChange - 1f) > 0.01f || newScale > 1.02f) {
                                    zoomScale = newScale
                                    if (newScale <= 1.02f) {
                                        panOffset = Offset.Zero
                                    } else {
                                        val maxPanX = (boxSize.width * (newScale - 1f)) / 2f
                                        val maxPanY = (boxSize.height * (newScale - 1f)) / 2f
                                        panOffset = Offset(
                                            (panOffset.x + panChange.x).coerceIn(-maxPanX, maxPanX),
                                            (panOffset.y + panChange.y).coerceIn(-maxPanY, maxPanY)
                                        )
                                    }
                                } else if (abs(panChange.y) >= 8f || abs(panChange.x) >= 12f) {
                                    // At 1x zoom, 2-finger drag scrolls the target display
                                    val sx = if (abs(panChange.x) >= 12f) (panChange.x / 18f).roundToInt() else 0
                                    val sy = if (abs(panChange.y) >= 8f) (panChange.y / 14f).roundToInt() else 0
                                    if (sx != 0 || sy != 0) {
                                        client.mouseScroll(sx, sy)
                                    }
                                }
                                pressed.forEach { it.consume() }
                            } else if (!wasMultiTouch) {
                                val p = pressed.first()
                                val dx = p.position.x - prevX
                                val dy = p.position.y - prevY
                                prevX = p.position.x
                                prevY = p.position.y
                                totalMoved += abs(dx) + abs(dy)
                                if (effectiveTrackpad) {
                                    if (abs(dx) >= 0.6f || abs(dy) >= 0.6f) {
                                        val speed = abs(dx) + abs(dy)
                                        val mult = if (speed < 4f) 1.0f else if (speed < 14f) 1.5f else 2.2f
                                        client.mouseMove((dx * mult).roundToInt(), (dy * mult).roundToInt())
                                    }
                                } else if (totalMoved > 14f) {
                                    mapToNormalized(p.position)?.let { (nx, ny) ->
                                        if (!touchDragging) {
                                            touchDragging = true
                                            client.mouseDownAbs(nx, ny, "left")
                                        } else {
                                            client.mouseMoveAbs(nx, ny)
                                        }
                                    }
                                }
                                p.consume()
                            }
                        }
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            val currentBmp = frame
            if (streaming && currentBmp != null) {
                Image(
                    bitmap = currentBmp.asImageBitmap(),
                    contentDescription = "PC Screen",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer(
                            scaleX = zoomScale,
                            scaleY = zoomScale,
                            translationX = panOffset.x,
                            translationY = panOffset.y,
                        )
                )
                // Floating live status + FPS badge in top-left (Portrait mode)
                if (!fullscreen) {
                    Surface(
                        shape = CircleShape,
                        color = OneColors.Bar.copy(alpha = 0.86f),
                        border = BorderStroke(
                            1.dp,
                            if (monitorIndex == 1 && monitorCount >= 2) OneColors.AccentBorder else OneColors.BorderSubtle
                        ),
                        modifier = Modifier.align(Alignment.TopStart).padding(10.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(OneColors.Accent)
                            )
                            Text(
                                text = buildString {
                                    append(if (monitorIndex == 1 && monitorCount >= 2) "Desktop 2" else "Desktop 1")
                                    if (streamFps > 0) append(" · $streamFps fps")
                                },
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Medium,
                                color = OneColors.TextPrimary
                            )
                        }
                    }
                }
                // Floating Zoom Reset badge when zoomed in
                if (zoomScale > 1.05f) {
                    Surface(
                        onClick = { resetZoom() },
                        shape = CircleShape,
                        color = OneColors.Bar.copy(alpha = 0.88f),
                        border = BorderStroke(1.dp, OneColors.AccentBorder),
                        modifier = Modifier
                            .align(if (fullscreen) Alignment.BottomStart else Alignment.TopEnd)
                            .padding(10.dp)
                    ) {
                        Text(
                            text = "${String.format("%.1f", zoomScale)}×  Reset",
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = OneColors.Accent,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                        )
                    }
                }
                // Landscape Fullscreen collapsible floating Quick-HUD
                if (fullscreen) {
                    Row(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (showFullscreenHud) {
                            Surface(
                                shape = CircleShape,
                                color = OneColors.Bar.copy(alpha = 0.90f),
                                border = BorderStroke(1.dp, OneColors.BorderStrong)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                ) {
                                    TextButton(
                                        onClick = {
                                            val next = if (monitorIndex == 0) 1 else 0
                                            onMonitorIndexChange(next)
                                            resetZoom()
                                            if (next == 1 && monitorCount < 2 && desktop2.driverInstalled) {
                                                enablingDesktop2 = true
                                                client.setDesktop2(true)
                                            } else {
                                                client.setScreenShare(true, targetFps, qualityForWidth(maxWidth), maxWidth, next)
                                            }
                                        },
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                    ) {
                                        Text(
                                            if (monitorIndex == 1) "D2" else "D1",
                                            color = OneColors.Accent,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }
                                    if (monitorIndex == 1 && monitorCount >= 2) {
                                        IconButton(
                                            onClick = {
                                                client.requestWindows()
                                                showWindowsSheet = true
                                            },
                                            modifier = Modifier.size(40.dp)
                                        ) {
                                            Icon(Icons.Outlined.Layers, contentDescription = "Windows", tint = OneColors.TextPrimary, modifier = Modifier.size(18.dp))
                                        }
                                    }
                                    IconButton(
                                        onClick = { showKeyboardBar = !showKeyboardBar },
                                        modifier = Modifier.size(40.dp)
                                    ) {
                                        Icon(
                                            Icons.Outlined.Keyboard,
                                            contentDescription = "Keyboard",
                                            tint = if (showKeyboardBar) OneColors.Accent else OneColors.TextPrimary,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                    TextButton(
                                        onClick = {
                                            maxWidth = nextPresetWidth(maxWidth)
                                            if (streaming) client.setScreenShare(true, targetFps, qualityForWidth(maxWidth), maxWidth, monitorIndex)
                                        },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                    ) {
                                        Text(presetLabel(maxWidth), color = OneColors.TextSecondary, fontSize = 12.sp)
                                    }
                                    TextButton(
                                        onClick = {
                                            targetFps = if (targetFps == 60) 30 else 60
                                            if (streaming) client.setScreenShare(true, targetFps, qualityForWidth(maxWidth), maxWidth, monitorIndex)
                                        },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                    ) {
                                        Text("${targetFps}fps", color = OneColors.TextSecondary, fontSize = 12.sp)
                                    }
                                    IconButton(
                                        onClick = {
                                            showFullscreenHud = false
                                            showKeyboardBar = false
                                            onToggleFullscreen(false)
                                        },
                                        modifier = Modifier.size(40.dp)
                                    ) {
                                        Icon(Icons.Outlined.FullscreenExit, contentDescription = "Exit Fullscreen", tint = OneColors.Danger, modifier = Modifier.size(20.dp))
                                    }
                                }
                            }
                        }
                        Surface(
                            onClick = { showFullscreenHud = !showFullscreenHud },
                            shape = CircleShape,
                            color = OneColors.Bar.copy(alpha = 0.78f),
                            border = BorderStroke(1.dp, if (showFullscreenHud) OneColors.AccentBorder else OneColors.BorderSubtle)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp)
                            ) {
                                Icon(
                                    Icons.Outlined.Tune,
                                    contentDescription = "Toggle Controls",
                                    tint = OneColors.Accent,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = if (streamFps > 0) "${streamFps}fps" else "HUD",
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = OneColors.TextPrimary
                                )
                            }
                        }
                    }
                }
            } else {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.padding(24.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.DesktopWindows,
                        contentDescription = null,
                        tint = if (monitorIndex == 1) OneColors.Accent else OneColors.TextMuted,
                        modifier = Modifier.size(32.dp)
                    )
                    Text(
                        if (!connected) "Connect to a PC first"
                        else if (enablingDesktop2) "Connecting Extended Desktop 2..."
                        else if (streaming) "Waiting for frame..."
                        else if (monitorIndex == 1) "Desktop 2 — Extended Display"
                        else "Desktop 1 — Primary Display",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = OneColors.TextPrimary
                    )
                    Text(
                        if (monitorIndex == 1 && monitorCount < 2)
                            "Adds an independent Windows extended monitor. Your PC mouse crosses over from Desktop 1, while phone touch and keyboard stay isolated to Desktop 2."
                        else if (monitorIndex == 1)
                            "Extended display active ($monitorCount monitors). Tap Start to stream Desktop 2, or open Windows to launch and move apps onto it."
                        else
                            "Pinch to zoom up to 4×. Cursor Mode glides the Windows mouse accurately; Touch Mode taps exact pixels.",
                        fontSize = 13.sp,
                        color = OneColors.TextMuted
                    )
                    if (connected && monitorIndex == 1 && monitorCount < 2) {
                        if (desktop2.driverInstalled) {
                            Button(
                                onClick = {
                                    enablingDesktop2 = true
                                    client.setDesktop2(true)
                                },
                                enabled = !enablingDesktop2,
                                shape = CircleShape,
                                modifier = Modifier.height(48.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = OneColors.Accent,
                                    contentColor = OneColors.TextOnAccent
                                )
                            ) {
                                Text(
                                    if (enablingDesktop2) "Enabling..." else "Enable Desktop 2",
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        } else {
                            OutlinedButton(
                                onClick = { client.installVirtualDisplay() },
                                shape = CircleShape,
                                modifier = Modifier.height(48.dp),
                                border = BorderStroke(1.dp, OneColors.AccentBorder)
                            ) {
                                Text("Install / Repair Virtual Display Driver", fontSize = 12.5.sp, color = OneColors.Accent)
                            }
                        }
                    }
                }
            }
        }

        // Thumb-reachable 48dp Action Bar directly under the stream (hidden in Landscape Fullscreen)
        if (!fullscreen) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                if (monitorIndex == 1 && monitorCount >= 2) {
                    FilledTonalButton(
                        onClick = {
                            client.requestWindows()
                            showWindowsSheet = true
                        },
                        enabled = connected,
                        modifier = Modifier.weight(1.3f).height(48.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp)
                    ) {
                        Icon(Icons.Outlined.Layers, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Windows", fontSize = 13.sp)
                    }
                } else {
                    FilledTonalButton(
                        onClick = { client.mouseClick("left", false) },
                        enabled = connected,
                        modifier = Modifier.weight(1.2f).height(48.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp)
                    ) { Text("Left Click", fontSize = 13.sp) }
                    FilledTonalButton(
                        onClick = { client.mouseClick("right", false) },
                        enabled = connected,
                        modifier = Modifier.weight(0.95f).height(48.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp)
                    ) { Text("Right", fontSize = 13.sp) }
                }
                OutlinedButton(
                    onClick = { showKeyboardBar = !showKeyboardBar },
                    enabled = connected,
                    modifier = Modifier.weight(1.1f).height(48.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp)
                ) { Text(if (showKeyboardBar) "Hide KB" else "Keyboard", fontSize = 13.sp) }
                Button(
                    onClick = {
                        if (monitorIndex == 1 && monitorCount < 2 && desktop2.driverInstalled) {
                            enablingDesktop2 = true
                            client.setDesktop2(true)
                        } else {
                            client.setScreenShare(!streaming, targetFps, qualityForWidth(maxWidth), maxWidth, monitorIndex)
                        }
                    },
                    enabled = connected,
                    modifier = Modifier.weight(1.1f).height(48.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (streaming) OneColors.DangerBg else OneColors.Accent,
                        contentColor = if (streaming) OneColors.Danger else OneColors.TextOnAccent
                    )
                ) {
                    Text(if (streaming) "Stop" else "Start", fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }

        // Inline Keyboard & Shortcuts Dropdown while streaming
        if (showKeyboardBar) {
            TonalCard {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = quickText,
                        onValueChange = { quickText = it },
                        placeholder = {
                            Text(
                                if (monitorIndex == 1 && desktop2.isolatedInput) "Type to Desktop 2 (isolated)..."
                                else "Type to PC..."
                            )
                        },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = {
                            if (quickText.isNotEmpty()) {
                                client.sendText(quickText)
                                quickText = ""
                            }
                        }),
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = {
                            if (quickText.isNotEmpty()) {
                                client.sendText(quickText)
                                quickText = ""
                            }
                        },
                        modifier = Modifier.height(50.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = OneColors.Accent, contentColor = OneColors.TextOnAccent)
                    ) { Text("Send") }
                }
                KeyboardShortcutsDropdown(client = client, connected = connected)
            }
        }

        // Focused secondary options strip (hidden in Landscape Fullscreen)
        if (!fullscreen) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                if (monitorIndex == 0) {
                    FilterChip(
                        selected = trackpadMode,
                        onClick = { trackpadMode = !trackpadMode },
                        label = { Text(if (trackpadMode) "Cursor" else "Touch", fontSize = 12.sp) },
                    )
                } else {
                    Text(
                        text = "Isolated to Desktop 2",
                        fontSize = 12.sp,
                        color = OneColors.TextMuted,
                        modifier = Modifier.weight(1f)
                    )
                }
                FilterChip(
                    selected = targetFps == 60,
                    onClick = {
                        targetFps = if (targetFps == 60) 30 else 60
                        if (streaming) client.setScreenShare(true, targetFps, qualityForWidth(maxWidth), maxWidth, monitorIndex)
                    },
                    label = { Text("${targetFps} FPS", fontSize = 12.sp) },
                )
                FilterChip(
                    selected = maxWidth > 854,
                    onClick = {
                        maxWidth = nextPresetWidth(maxWidth)
                        if (streaming) client.setScreenShare(true, targetFps, qualityForWidth(maxWidth), maxWidth, monitorIndex)
                    },
                    label = { Text(presetLabel(maxWidth), fontSize = 12.sp) },
                )
            }
        }
    }

    // Desktop 2 Window Manager & App Launcher Bottom Sheet
    if (showWindowsSheet) {
        ModalBottomSheet(
            onDismissRequest = { showWindowsSheet = false },
            containerColor = OneColors.Surface,
            contentColor = OneColors.TextPrimary,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 24.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Desktop 2 Windows",
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = OneColors.TextPrimary
                    )
                    IconButton(onClick = { client.requestWindows() }) {
                        Icon(Icons.Outlined.Refresh, contentDescription = "Refresh windows", tint = OneColors.Accent)
                    }
                }

                // Quick Launch on Desktop 2 (never steals focus from Desktop 1)
                Text("Launch directly on Desktop 2", fontSize = 12.5.sp, color = OneColors.TextMuted)
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.horizontalScroll(rememberScrollState())
                ) {
                    listOf(
                        "Chrome" to "chrome",
                        "Edge" to "msedge",
                        "Notepad" to "notepad",
                        "Terminal" to "wt",
                        "Explorer" to "explorer"
                    ).forEach { (label, cmd) ->
                        AssistChip(
                            onClick = { client.launchOnDesktop2(cmd) },
                            leadingIcon = {
                                Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = null, modifier = Modifier.size(14.dp))
                            },
                            label = { Text(label, fontSize = 12.sp) }
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = launchAppText,
                        onValueChange = { launchAppText = it },
                        placeholder = { Text("App or URL (e.g. spotify, calc)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = {
                            if (launchAppText.isNotBlank()) {
                                client.launchOnDesktop2(launchAppText.trim())
                                launchAppText = ""
                            }
                        },
                        modifier = Modifier.height(50.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = OneColors.Accent, contentColor = OneColors.TextOnAccent)
                    ) { Text("Open") }
                }

                HorizontalDivider(color = OneColors.BorderSubtle)
                Text("Move open apps between monitors", fontSize = 12.5.sp, color = OneColors.TextMuted)

                if (remoteWindows.isEmpty()) {
                    Text("No open windows found.", fontSize = 13.sp, color = OneColors.TextMuted)
                } else {
                    remoteWindows.forEach { win ->
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = OneColors.Canvas,
                            border = BorderStroke(1.dp, if (win.onDesktop2) OneColors.AccentBorder else OneColors.BorderSubtle),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = win.title,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = OneColors.TextPrimary,
                                        maxLines = 1
                                    )
                                    Text(
                                        text = if (win.onDesktop2) "On Desktop 2" else "On Desktop 1",
                                        fontSize = 11.sp,
                                        color = if (win.onDesktop2) OneColors.Accent else OneColors.TextMuted
                                    )
                                }
                                if (win.onDesktop2) {
                                    OutlinedButton(
                                        onClick = { client.moveWindow(win.hwnd, 0) },
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                        modifier = Modifier.height(38.dp)
                                    ) { Text("To D1", fontSize = 12.sp) }
                                } else {
                                    Button(
                                        onClick = { client.moveWindow(win.hwnd, 1) },
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                        modifier = Modifier.height(38.dp),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = OneColors.Accent,
                                            contentColor = OneColors.TextOnAccent
                                        )
                                    ) { Text("To D2", fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun MediaScreen(client: OneControllClient, micStreamer: PhoneMicStreamer) {
    val context = LocalContext.current
    val connected by client.connected.collectAsState()
    val micActive by micStreamer.active.collectAsState()
    val micMuted by micStreamer.muted.collectAsState()
    val micLevel by micStreamer.level.collectAsState()
    val micDb by micStreamer.db.collectAsState()

    // Backed by OneControllSession + OneControllService so camera & mic NEVER stop on tab switch or background!
    val cameraActive by OneControllSession.cameraActive.collectAsState()
    val camActualFps by CameraFrameEncoder.actualFps.collectAsState()
    val useFrontCamera by OneControllSession.useFrontCamera.collectAsState()
    val torchEnabled by OneControllSession.torchEnabled.collectAsState()
    val linearZoom by OneControllSession.linearZoom.collectAsState()
    val camResHeight by OneControllSession.camResHeight.collectAsState()
    val camFps by OneControllSession.camFps.collectAsState()

    var hasMicPerm by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
    }
    var hasCamPerm by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }

    val micPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasMicPerm = granted
        if (granted && connected) OneControllSession.startMic(context)
    }
    val camPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasCamPerm = granted
        if (granted && connected) OneControllSession.startCamera(context)
    }

    // Detach ONLY the local PreviewView when leaving the tab — camera keeps streaming in the background service!
    DisposableEffect(Unit) {
        onDispose {
            OneControllSession.attachPreview(null)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Phone Microphone Card
        TonalCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Phone Microphone", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                    Text(
                        if (micActive) "Streaming in background until stopped" else "48 kHz + Echo Cancel & Noise Suppression",
                        fontSize = 12.sp,
                        color = if (micActive) OneColors.Accent else OneColors.TextSecondary
                    )
                }
                Button(
                    onClick = {
                        if (micActive) {
                            OneControllSession.stopMic(context)
                        } else if (!hasMicPerm) {
                            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        } else {
                            OneControllSession.startMic(context)
                        }
                    },
                    enabled = connected,
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (micActive) OneColors.DangerBg else OneColors.Accent,
                        contentColor = if (micActive) OneColors.Danger else OneColors.TextOnAccent
                    )
                ) {
                    Text(if (micActive) "Stop Mic" else "Start Mic", fontWeight = FontWeight.SemiBold)
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                LinearProgressIndicator(
                    progress = { if (micActive && !micMuted) micLevel else 0f },
                    modifier = Modifier.weight(1f).height(8.dp).clip(CircleShape),
                    color = when {
                        !micActive || micMuted -> OneColors.TextMuted
                        micDb >= -6f -> OneColors.Danger
                        micDb >= -14f -> OneColors.Warning
                        else -> OneColors.Accent
                    },
                    trackColor = OneColors.Canvas,
                )
                Text(
                    text = when {
                        !micActive -> "Off"
                        micMuted -> "Muted"
                        micDb <= -59f -> "-∞ dB"
                        else -> "${micDb.roundToInt()} dB"
                    },
                    fontSize = 12.sp,
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    color = when {
                        !micActive || micMuted -> OneColors.TextMuted
                        micDb >= -6f -> OneColors.Danger
                        micDb >= -14f -> OneColors.Warning
                        else -> OneColors.Accent
                    },
                    modifier = Modifier.width(56.dp),
                    textAlign = androidx.compose.ui.text.style.TextAlign.End
                )
            }

            if (micActive) {
                OutlinedButton(
                    onClick = { micStreamer.setMuted(!micMuted) },
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                    border = BorderStroke(1.dp, if (micMuted) OneColors.DangerBorder else OneColors.BorderStrong)
                ) {
                    Text(if (micMuted) "Unmute Microphone" else "Mute Microphone", color = if (micMuted) OneColors.Danger else OneColors.TextPrimary)
                }
            }
        }

        // Pro Phone Camera Card (Background Foreground-Service Powered!)
        TonalCard {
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
                        Text("Phone Camera", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                        if (cameraActive) {
                            Surface(
                                shape = CircleShape,
                                color = OneColors.AccentContainer,
                                border = BorderStroke(1.dp, OneColors.AccentBorder)
                            ) {
                                Text(
                                    text = "${camActualFps} fps",
                                    fontSize = 11.sp,
                                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                                    fontWeight = FontWeight.SemiBold,
                                    color = OneColors.Accent,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                    Text(
                        if (cameraActive) "${camResHeight}p · target ${camFps} FPS" else "Discord / Messenger Native Webcam",
                        fontSize = 12.sp,
                        color = if (cameraActive) OneColors.Accent else OneColors.TextSecondary
                    )
                }
                Button(
                    onClick = {
                        if (cameraActive) {
                            OneControllSession.stopCamera(context)
                        } else if (!hasCamPerm) {
                            camPermLauncher.launch(Manifest.permission.CAMERA)
                        } else {
                            OneControllSession.startCamera(context)
                        }
                    },
                    enabled = connected,
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (cameraActive) OneColors.DangerBg else OneColors.Accent,
                        contentColor = if (cameraActive) OneColors.Danger else OneColors.TextOnAccent
                    )
                ) {
                    Text(if (cameraActive) "Stop Cam" else "Start Cam", fontWeight = FontWeight.SemiBold)
                }
            }

            // Camera Resolution & FPS controls
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                FilterChip(selected = camResHeight == 480, onClick = { OneControllSession.setCamResolution(480) }, label = { Text("480p") })
                FilterChip(selected = camResHeight == 720, onClick = { OneControllSession.setCamResolution(720) }, label = { Text("720p") })
                FilterChip(selected = camResHeight == 1080, onClick = { OneControllSession.setCamResolution(1080) }, label = { Text("1080p") })
                Spacer(Modifier.weight(1f))
                FilterChip(
                    selected = camFps >= 60,
                    onClick = {
                        val nextFps = when {
                            camFps < 30 -> 30
                            camFps == 30 -> 60
                            else -> 30
                        }
                        OneControllSession.setCamFps(nextFps)
                    },
                    label = { Text("${camFps} FPS") }
                )
            }

            if (cameraActive && hasCamPerm) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(250.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(OneColors.Canvas)
                ) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            PreviewView(ctx).also { pv ->
                                OneControllSession.attachPreview(pv.surfaceProvider)
                            }
                        }
                    )
                }

                // Zoom Slider
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Zoom", fontSize = 12.sp, color = OneColors.TextSecondary)
                    Slider(
                        value = linearZoom,
                        onValueChange = { OneControllSession.setZoom(it) },
                        modifier = Modifier.weight(1f)
                    )
                    Text("${String.format("%.1f", 1f + linearZoom * 3f)}×", fontSize = 12.sp, color = OneColors.Accent)
                }

                // Front/Rear + Flashlight controls
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = { OneControllSession.setFrontCamera(!useFrontCamera) },
                        modifier = Modifier.weight(1f).height(44.dp)
                    ) {
                        Text(if (useFrontCamera) "Rear Cam" else "Front Cam")
                    }
                    OutlinedButton(
                        onClick = { OneControllSession.setTorch(!torchEnabled) },
                        enabled = !useFrontCamera,
                        modifier = Modifier.weight(1f).height(44.dp),
                        border = BorderStroke(1.dp, if (torchEnabled) OneColors.AccentBorder else OneColors.BorderStrong)
                    ) {
                        Text(if (torchEnabled) "Flash: ON" else "Flash: OFF", color = if (torchEnabled) OneColors.Accent else OneColors.TextPrimary)
                    }
                }
            } else {
                Text(
                    "Camera runs in a foreground service so you can switch tabs or minimize OneControll without interrupting Discord/Messenger.",
                    fontSize = 12.sp,
                    color = OneColors.TextMuted
                )
            }
        }
    }
}
