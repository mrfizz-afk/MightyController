package dev.onecontroll.phone.ui

import android.Manifest
import android.content.pm.PackageManager
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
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
import dev.onecontroll.phone.media.PhoneMicStreamer
import dev.onecontroll.phone.net.OneControllClient
import dev.onecontroll.phone.service.OneControllSession
import dev.onecontroll.phone.theme.OneColors
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
fun ScreenScreen(client: OneControllClient) {
    val connected by client.connected.collectAsState()
    val streaming by client.streaming.collectAsState()
    val frame by client.screenFrame.collectAsState()
    val monitorCount by client.monitorCount.collectAsState()

    var targetFps by remember { mutableIntStateOf(30) }
    var maxWidth by remember { mutableIntStateOf(960) }
    // 0 = Mirror Primary Display, 1 = 2nd Monitor (Extended Display)
    var monitorIndex by remember { mutableIntStateOf(0) }
    // Trackpad mode = precision relative cursor anywhere on stream (default); Touch mode = direct tap-to-pixel
    var trackpadMode by remember { mutableStateOf(true) }
    var zoomScale by remember { mutableFloatStateOf(1f) }
    var panOffset by remember { mutableStateOf(Offset.Zero) }
    var showKeyboardBar by remember { mutableStateOf(false) }
    var quickText by remember { mutableStateOf("") }
    var boxSize by remember { mutableStateOf(IntSize.Zero) }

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
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Live PC Screen with Pinch-to-Zoom (1x-4x), Pan, 2nd Monitor Support & Dual Cursor/Touch Mode
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(14.dp))
                .background(androidx.compose.ui.graphics.Color(0xFF080A0D))
                .border(1.dp, if (streaming) OneColors.AccentBorder else OneColors.BorderSubtle, RoundedCornerShape(14.dp))
                .onSizeChanged { boxSize = it }
                .pointerInput(connected, streaming, trackpadMode, boxSize) {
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
                                    if (trackpadMode) {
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
                                } else if (abs(panChange.y) >= 8f) {
                                    // At 1x zoom, 2-finger vertical drag scrolls the PC window!
                                    client.mouseScroll(0, (panChange.y / 14f).roundToInt())
                                }
                                pressed.forEach { it.consume() }
                            } else if (!wasMultiTouch) {
                                val p = pressed.first()
                                val dx = p.position.x - prevX
                                val dy = p.position.y - prevY
                                prevX = p.position.x
                                prevY = p.position.y
                                totalMoved += abs(dx) + abs(dy)
                                if (trackpadMode) {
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
                // Floating Zoom Reset badge in top-right when zoomed in
                if (zoomScale > 1.05f) {
                    Surface(
                        onClick = { resetZoom() },
                        shape = CircleShape,
                        color = OneColors.Bar.copy(alpha = 0.88f),
                        border = BorderStroke(1.dp, OneColors.AccentBorder),
                        modifier = Modifier.align(Alignment.TopEnd).padding(10.dp)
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
            } else {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(24.dp)
                ) {
                    Text(
                        if (!connected) "Connect to a PC first"
                        else if (streaming) "Waiting for frame..."
                        else if (monitorIndex == 1) "Desktop 2 (2nd Monitor)"
                        else "Desktop 1 (Primary)",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = OneColors.TextPrimary
                    )
                    Text(
                        if (monitorIndex == 1 && monitorCount < 2)
                            "Windows currently reports 1 display. Tap below to extend displays (or install Virtual Display Driver on PC) so Desktop 2 runs completely separate apps from Desktop 1."
                        else if (monitorIndex == 1)
                            "Desktop 2 detected ($monitorCount displays). Tap Start to stream your separate 2nd desktop — move your PC mouse across the edge right onto your phone!"
                        else
                            "Pinch to zoom up to 4×. Cursor Mode glides the Windows mouse accurately; Touch Mode taps exact pixels.",
                        fontSize = 12.5.sp,
                        color = OneColors.TextMuted
                    )
                    if (connected && monitorIndex == 1 && monitorCount < 2) {
                        OutlinedButton(
                            onClick = { client.setupVirtualDisplay() },
                            shape = CircleShape,
                            border = BorderStroke(1.dp, OneColors.AccentBorder)
                        ) {
                            Text("Extend / Setup Desktop 2 on PC", fontSize = 12.5.sp, color = OneColors.Accent)
                        }
                    }
                }
            }
        }

        // Quick Mouse Click + Keyboard strip right under the stream
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
            FilledTonalButton(
                onClick = { client.mouseClick("left", false) },
                enabled = connected,
                modifier = Modifier.weight(1.2f).height(44.dp),
                contentPadding = PaddingValues(horizontal = 8.dp)
            ) { Text("Left Click", fontSize = 12.5.sp) }
            FilledTonalButton(
                onClick = { client.mouseClick("right", false) },
                enabled = connected,
                modifier = Modifier.weight(1.1f).height(44.dp),
                contentPadding = PaddingValues(horizontal = 8.dp)
            ) { Text("Right", fontSize = 12.5.sp) }
            OutlinedButton(
                onClick = { showKeyboardBar = !showKeyboardBar },
                enabled = connected,
                modifier = Modifier.weight(1.1f).height(44.dp),
                contentPadding = PaddingValues(horizontal = 8.dp)
            ) { Text(if (showKeyboardBar) "Hide KB" else "Keyboard", fontSize = 12.5.sp) }
            Button(
                onClick = { client.setScreenShare(!streaming, targetFps, 52, maxWidth, monitorIndex) },
                enabled = connected,
                modifier = Modifier.weight(1.2f).height(44.dp),
                contentPadding = PaddingValues(horizontal = 8.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (streaming) OneColors.DangerBg else OneColors.Accent,
                    contentColor = if (streaming) OneColors.Danger else OneColors.TextOnAccent
                )
            ) {
                Text(if (streaming) "Stop" else "Start", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        // Inline Keyboard & Shortcuts Dropdown while streaming
        if (showKeyboardBar) {
            TonalCard {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = quickText,
                        onValueChange = { quickText = it },
                        placeholder = { Text("Type to PC...") },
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

        // Clean /impeccable single-row Display & Mode strip
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
            FilterChip(
                selected = monitorIndex == 0,
                onClick = {
                    monitorIndex = 0
                    if (streaming) client.setScreenShare(true, targetFps, 52, maxWidth, 0)
                },
                label = { Text("Desktop 1", fontSize = 11.5.sp) },
            )
            FilterChip(
                selected = monitorIndex == 1,
                onClick = {
                    monitorIndex = 1
                    if (streaming) client.setScreenShare(true, targetFps, 52, maxWidth, 1)
                },
                label = { Text("Desktop 2", fontSize = 11.5.sp) },
            )
            FilterChip(
                selected = trackpadMode,
                onClick = { trackpadMode = !trackpadMode },
                label = { Text(if (trackpadMode) "Cursor" else "Touch", fontSize = 11.5.sp) },
            )
            FilterChip(
                selected = maxWidth == 1280,
                onClick = {
                    maxWidth = if (maxWidth == 960) 1280 else 960
                    if (streaming) client.setScreenShare(true, targetFps, if (maxWidth == 960) 48 else 58, maxWidth, monitorIndex)
                },
                label = { Text(if (maxWidth == 960) "Fast" else "720p", fontSize = 11.5.sp) },
            )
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

    // Backed by OneControllSession + OneControllService so camera & mic NEVER stop on tab switch or background!
    val cameraActive by OneControllSession.cameraActive.collectAsState()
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

            LinearProgressIndicator(
                progress = { if (micActive && !micMuted) micLevel else 0f },
                modifier = Modifier.fillMaxWidth().height(8.dp).clip(CircleShape),
                color = OneColors.Accent,
                trackColor = OneColors.Canvas,
            )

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
                    Text("Phone Camera", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                    Text(
                        if (cameraActive) "Live in background until stopped" else "Discord / Messenger Native Webcam",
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
                    selected = camFps == 30,
                    onClick = { OneControllSession.setCamFps(if (camFps == 30) 15 else 30) },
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
