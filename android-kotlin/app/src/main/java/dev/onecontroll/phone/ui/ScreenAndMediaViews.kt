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
import dev.onecontroll.phone.media.CameraFrameEncoder
import dev.onecontroll.phone.media.PhoneMicStreamer
import dev.onecontroll.phone.net.OneControllClient
import dev.onecontroll.phone.theme.OneColors
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
fun ScreenScreen(client: OneControllClient) {
    val connected by client.connected.collectAsState()
    val streaming by client.streaming.collectAsState()
    val frame by client.screenFrame.collectAsState()

    var targetFps by remember { mutableIntStateOf(30) }
    var maxWidth by remember { mutableIntStateOf(960) }
    // Trackpad mode = precision relative cursor anywhere on stream (default); Touch mode = direct tap-to-pixel
    var trackpadMode by remember { mutableStateOf(true) }
    var zoomed by remember { mutableStateOf(false) }
    var showKeyboardBar by remember { mutableStateOf(false) }
    var quickText by remember { mutableStateOf("") }
    var boxSize by remember { mutableStateOf(IntSize.Zero) }

    fun mapToNormalized(offset: Offset): Pair<Float, Float>? {
        val bmp = frame ?: return null
        if (boxSize.width <= 0 || boxSize.height <= 0) return null
        val bw = bmp.width.toFloat()
        val bh = bmp.height.toFloat()
        val vw = boxSize.width.toFloat()
        val vh = boxSize.height.toFloat()
        val scale = minOf(vw / bw, vh / bh)
        val drawnW = bw * scale
        val drawnH = bh * scale
        val left = (vw - drawnW) / 2f
        val top = (vh - drawnH) / 2f
        val nx = ((offset.x - left) / drawnW).coerceIn(0f, 1f)
        val ny = ((offset.y - top) / drawnH).coerceIn(0f, 1f)
        return nx to ny
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Live PC Screen with Dual Mode: Precision Trackpad OR Direct Touch
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(14.dp))
                .background(androidx.compose.ui.graphics.Color(0xFF080A0D))
                .border(1.dp, if (streaming) OneColors.AccentBorder else OneColors.BorderSubtle, RoundedCornerShape(14.dp))
                .onSizeChanged { boxSize = it }
                .pointerInput(connected, streaming, trackpadMode) {
                    if (!connected || !streaming || !trackpadMode) return@pointerInput
                    // Precision Trackpad Mode on top of live stream:
                    // 1-finger drag = accurate cursor, tap = left click, 2-finger drag = smooth scroll
                    var lastTapMs = 0L
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val downTime = System.currentTimeMillis()
                        var totalMoved = 0f
                        var prevX = down.position.x
                        var prevY = down.position.y
                        var wasTwoFinger = false

                        while (true) {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.filter { it.pressed }
                            if (pressed.isEmpty()) {
                                val elapsed = System.currentTimeMillis() - downTime
                                if (!wasTwoFinger && totalMoved < 14f) {
                                    if (elapsed > 450) {
                                        client.mouseClick("right", false)
                                    } else if (System.currentTimeMillis() - lastTapMs < 280) {
                                        client.mouseClick("left", true)
                                        lastTapMs = 0L
                                    } else {
                                        client.mouseClick("left", false)
                                        lastTapMs = System.currentTimeMillis()
                                    }
                                }
                                break
                            }
                            if (pressed.size >= 2) {
                                wasTwoFinger = true
                                val avgY = pressed.map { it.position.y }.average().toFloat()
                                val dy = avgY - prevY
                                if (abs(dy) >= 10f) {
                                    client.mouseScroll(0, (dy / 14f).roundToInt())
                                    prevY = avgY
                                }
                                pressed.forEach { it.consume() }
                            } else {
                                val p = pressed.first()
                                val dx = p.position.x - prevX
                                val dy = p.position.y - prevY
                                prevX = p.position.x
                                prevY = p.position.y
                                totalMoved += abs(dx) + abs(dy)
                                if (abs(dx) >= 0.6f || abs(dy) >= 0.6f) {
                                    // Precision scaling: fine slow movements stay 1:1, faster flicks accelerate
                                    val speed = abs(dx) + abs(dy)
                                    val mult = if (speed < 4f) 1.0f else if (speed < 14f) 1.5f else 2.2f
                                    client.mouseMove((dx * mult).roundToInt(), (dy * mult).roundToInt())
                                }
                                p.consume()
                            }
                        }
                    }
                }
                .pointerInput(connected, streaming, trackpadMode, frame, boxSize) {
                    if (!connected || !streaming || trackpadMode) return@pointerInput
                    detectTapGestures(
                        onTap = { pos ->
                            mapToNormalized(pos)?.let { (nx, ny) -> client.mouseTapAbs(nx, ny, "left", false) }
                        },
                        onDoubleTap = { pos ->
                            mapToNormalized(pos)?.let { (nx, ny) -> client.mouseTapAbs(nx, ny, "left", true) }
                        },
                        onLongPress = { pos ->
                            mapToNormalized(pos)?.let { (nx, ny) -> client.mouseTapAbs(nx, ny, "right", false) }
                        }
                    )
                }
                .pointerInput(connected, streaming, trackpadMode, frame, boxSize) {
                    if (!connected || !streaming || trackpadMode) return@pointerInput
                    var lastDragPos = Offset.Zero
                    detectDragGestures(
                        onDragStart = { start ->
                            lastDragPos = start
                            mapToNormalized(start)?.let { (nx, ny) -> client.mouseDownAbs(nx, ny, "left") }
                        },
                        onDrag = { change, _ ->
                            change.consume()
                            lastDragPos = change.position
                            mapToNormalized(change.position)?.let { (nx, ny) -> client.mouseMoveAbs(nx, ny) }
                        },
                        onDragEnd = {
                            mapToNormalized(lastDragPos)?.let { (nx, ny) -> client.mouseUpAbs(nx, ny, "left") }
                        },
                        onDragCancel = {
                            mapToNormalized(lastDragPos)?.let { (nx, ny) -> client.mouseUpAbs(nx, ny, "left") }
                        }
                    )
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
                            scaleX = if (zoomed) 1.85f else 1f,
                            scaleY = if (zoomed) 1.85f else 1f,
                        )
                )
            } else {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
                    Text(
                        if (!connected) "Connect to a PC first" else if (streaming) "Waiting for frame..." else "Screen share paused",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = OneColors.TextPrimary
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Cursor Mode lets you glide the Windows mouse with full precision while watching the live screen. Switch to Direct Touch anytime.",
                        fontSize = 12.5.sp,
                        color = OneColors.TextMuted
                    )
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
                onClick = { client.setScreenShare(!streaming, targetFps, 52, maxWidth) },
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

        // Inline Keyboard & Shortcuts bar while streaming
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
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.fillMaxWidth()) {
                    QuickKeyChip("Enter", connected, Modifier.weight(1f)) { client.pressKey("enter") }
                    QuickKeyChip("Back", connected, Modifier.weight(1f)) { client.pressKey("backspace") }
                    QuickKeyChip("Esc", connected, Modifier.weight(1f)) { client.pressKey("escape") }
                    QuickKeyChip("Tab", connected, Modifier.weight(1f)) { client.pressKey("tab") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp), modifier = Modifier.fillMaxWidth()) {
                    QuickKeyChip("Ctrl+C", connected, Modifier.weight(1f)) { client.pressKey("ctrl+c") }
                    QuickKeyChip("Ctrl+V", connected, Modifier.weight(1f)) { client.pressKey("ctrl+v") }
                    QuickKeyChip("Alt+Tab", connected, Modifier.weight(1f)) { client.pressKey("alt+tab") }
                    QuickKeyChip("Win+D", connected, Modifier.weight(1f)) { client.pressKey("win+d") }
                }
            }
        }

        // Compact Stream & Mode chips
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
            FilterChip(
                selected = trackpadMode,
                onClick = { trackpadMode = true },
                label = { Text("Cursor", fontSize = 11.5.sp) },
            )
            FilterChip(
                selected = !trackpadMode,
                onClick = { trackpadMode = false },
                label = { Text("Touch", fontSize = 11.5.sp) },
            )
            FilterChip(
                selected = zoomed,
                onClick = { zoomed = !zoomed },
                label = { Text(if (zoomed) "2×" else "1×", fontSize = 11.5.sp) },
            )
            FilterChip(
                selected = maxWidth == 960,
                onClick = {
                    maxWidth = if (maxWidth == 960) 1280 else 960
                    if (streaming) client.setScreenShare(true, targetFps, if (maxWidth == 960) 48 else 58, maxWidth)
                },
                label = { Text(if (maxWidth == 960) "Fast" else "720p", fontSize = 11.5.sp) },
            )
        }
    }
}

@Composable
fun MediaScreen(client: OneControllClient, micStreamer: PhoneMicStreamer) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val connected by client.connected.collectAsState()
    val micActive by micStreamer.active.collectAsState()
    val micMuted by micStreamer.muted.collectAsState()
    val micLevel by micStreamer.level.collectAsState()

    var cameraActive by remember { mutableStateOf(false) }
    var useFrontCamera by remember { mutableStateOf(false) }
    var torchEnabled by remember { mutableStateOf(false) }
    var linearZoom by remember { mutableFloatStateOf(0f) }
    var camResHeight by remember { mutableIntStateOf(480) } // 480 (lowest latency), 720, 1080
    var camFps by remember { mutableIntStateOf(20) }
    var boundCamera by remember { mutableStateOf<Camera?>(null) }

    var hasMicPerm by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
    }
    var hasCamPerm by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }

    val micPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasMicPerm = granted
        if (granted && connected) micStreamer.start()
    }
    val camPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasCamPerm = granted
        if (granted && connected) {
            cameraActive = true
            client.setPhoneCamera(true)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            if (cameraActive) {
                cameraActive = false
                client.setPhoneCamera(false)
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Phone Microphone Card (with hardware Echo Canceler + Noise Suppression)
        TonalCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Phone Microphone", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                    Text("48 kHz + Echo Cancel & Noise Suppression", fontSize = 12.sp, color = OneColors.TextSecondary)
                }
                Button(
                    onClick = {
                        if (micActive) {
                            micStreamer.stop()
                        } else if (!hasMicPerm) {
                            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        } else {
                            micStreamer.start()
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

            Text(
                "Tip: To avoid echo, keep PC speaker output muted and route OneControll PC to VB-Cable Input for Discord/Messenger.",
                fontSize = 11.5.sp,
                color = OneColors.TextMuted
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

        // Pro Phone Camera Card (Discord / Messenger / OBS Virtual Camera Ready)
        TonalCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Phone Camera", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                    Text("Discord / Messenger / OBS Webcam", fontSize = 12.sp, color = OneColors.TextSecondary)
                }
                Button(
                    onClick = {
                        if (cameraActive) {
                            cameraActive = false
                            torchEnabled = false
                            boundCamera = null
                            client.setPhoneCamera(false)
                        } else if (!hasCamPerm) {
                            camPermLauncher.launch(Manifest.permission.CAMERA)
                        } else {
                            cameraActive = true
                            client.setPhoneCamera(true)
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
                FilterChip(selected = camResHeight == 480, onClick = { camResHeight = 480 }, label = { Text("480p") })
                FilterChip(selected = camResHeight == 720, onClick = { camResHeight = 720 }, label = { Text("720p") })
                FilterChip(selected = camResHeight == 1080, onClick = { camResHeight = 1080 }, label = { Text("1080p") })
                Spacer(Modifier.weight(1f))
                FilterChip(
                    selected = camFps == 30,
                    onClick = { camFps = if (camFps == 30) 15 else 30 },
                    label = { Text("${camFps} FPS") }
                )
            }

            if (cameraActive && hasCamPerm) {
                val cameraExecutor = remember { Executors.newSingleThreadExecutor() }
                DisposableEffect(Unit) { onDispose { cameraExecutor.shutdown() } }

                val targetSize = when (camResHeight) {
                    480 -> Size(640, 480)
                    1080 -> Size(1920, 1080)
                    else -> Size(1280, 720)
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(260.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(OneColors.Canvas)
                ) {
                    key(useFrontCamera, camResHeight) {
                        AndroidView(
                            modifier = Modifier.fillMaxSize(),
                            factory = { ctx ->
                                val previewView = PreviewView(ctx)
                                val cameraProviderFuture = ProcessCameraProvider.getInstance(ctx)
                                cameraProviderFuture.addListener({
                                    val provider = cameraProviderFuture.get()
                                    val preview = Preview.Builder().build().also {
                                        it.surfaceProvider = previewView.surfaceProvider
                                    }
                                    @Suppress("DEPRECATION")
                                    val analysis = ImageAnalysis.Builder()
                                        .setTargetResolution(targetSize)
                                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                                        .build()
                                        .also { ia ->
                                            ia.setAnalyzer(cameraExecutor) { image ->
                                                CameraFrameEncoder.encodeAndSend(
                                                    image,
                                                    client,
                                                    targetFps = camFps,
                                                    jpegQuality = if (camResHeight >= 1080) 48 else 55
                                                )
                                            }
                                        }
                                    val selector = if (useFrontCamera) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                                    runCatching {
                                        provider.unbindAll()
                                        val cam = provider.bindToLifecycle(lifecycleOwner, selector, preview, analysis)
                                        boundCamera = cam
                                        cam.cameraControl.setLinearZoom(linearZoom)
                                        if (!useFrontCamera) {
                                            cam.cameraControl.enableTorch(torchEnabled)
                                        }
                                    }
                                }, ContextCompat.getMainExecutor(ctx))
                                previewView
                            }
                        )
                    }
                }

                // Zoom Slider
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Zoom", fontSize = 12.sp, color = OneColors.TextSecondary)
                    Slider(
                        value = linearZoom,
                        onValueChange = { z ->
                            linearZoom = z
                            boundCamera?.cameraControl?.setLinearZoom(z)
                        },
                        modifier = Modifier.weight(1f)
                    )
                    Text("${String.format("%.1f", 1f + linearZoom * 3f)}×", fontSize = 12.sp, color = OneColors.Accent)
                }

                // Front/Rear + Flashlight controls
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = {
                            useFrontCamera = !useFrontCamera
                            if (useFrontCamera) torchEnabled = false
                        },
                        modifier = Modifier.weight(1f).height(44.dp)
                    ) {
                        Text(if (useFrontCamera) "Rear Cam" else "Front Cam")
                    }
                    OutlinedButton(
                        onClick = {
                            torchEnabled = !torchEnabled
                            boundCamera?.cameraControl?.enableTorch(torchEnabled)
                        },
                        enabled = !useFrontCamera,
                        modifier = Modifier.weight(1f).height(44.dp),
                        border = BorderStroke(1.dp, if (torchEnabled) OneColors.AccentBorder else OneColors.BorderStrong)
                    ) {
                        Text(if (torchEnabled) "Flash: ON" else "Flash: OFF", color = if (torchEnabled) OneColors.Accent else OneColors.TextPrimary)
                    }
                }
            } else {
                Text(
                    "Use in Discord / Messenger: Start Camera here, open OBS Studio on PC → Add Browser Source (http://127.0.0.1:7878/camera) → Start Virtual Camera → select OBS Virtual Camera in Discord/Messenger.",
                    fontSize = 12.sp,
                    color = OneColors.TextMuted
                )
            }
        }
    }
}
