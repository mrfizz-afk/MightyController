package dev.onecontroll.phone.ui

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.HapticFeedbackConstants
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Sensors
import androidx.compose.material.icons.outlined.SportsEsports
import androidx.compose.material.icons.outlined.Vibration
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.onecontroll.phone.net.OneControllClient
import dev.onecontroll.phone.theme.OneColors
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

enum class GamepadLayout(
    val modeId: Int,
    val label: String,
    val south: String,
    val east: String,
    val west: String,
    val north: String,
    val lb: String,
    val rb: String,
    val lt: String,
    val rt: String,
    val backLabel: String,
    val startLabel: String,
    val homeLabel: String,
    val accent: Color,
) {
    PS5(
        modeId = 1,
        label = "PS5",
        south = "✕",
        east = "○",
        west = "□",
        north = "△",
        lb = "L1",
        rb = "R1",
        lt = "L2",
        rt = "R2",
        backLabel = "Create",
        startLabel = "Opt",
        homeLabel = "PS",
        accent = Color(0xFF4EA8FF),
    ),
    XBOX(
        modeId = 0,
        label = "Xbox",
        south = "A",
        east = "B",
        west = "X",
        north = "Y",
        lb = "LB",
        rb = "RB",
        lt = "LT",
        rt = "RT",
        backLabel = "View",
        startLabel = "Menu",
        homeLabel = "Xbox",
        accent = Color(0xFF38D46A),
    ),
    NINTENDO(
        modeId = 2,
        label = "Switch",
        south = "B",
        east = "A",
        west = "Y",
        north = "X",
        lb = "L",
        rb = "R",
        lt = "ZL",
        rt = "ZR",
        backLabel = "−",
        startLabel = "+",
        homeLabel = "Home",
        accent = Color(0xFFFF4D5A),
    ),
}

// Button bit indices matching src/gamepad.rs
private const val BTN_SOUTH = 1 shl 0
private const val BTN_EAST = 1 shl 1
private const val BTN_WEST = 1 shl 2
private const val BTN_NORTH = 1 shl 3
private const val BTN_LB = 1 shl 4
private const val BTN_RB = 1 shl 5
private const val BTN_BACK = 1 shl 6
private const val BTN_START = 1 shl 7
private const val BTN_GUIDE = 1 shl 8
private const val BTN_L3 = 1 shl 9
private const val BTN_R3 = 1 shl 10
private const val BTN_DPAD_UP = 1 shl 11
private const val BTN_DPAD_DOWN = 1 shl 12
private const val BTN_DPAD_LEFT = 1 shl 13
private const val BTN_DPAD_RIGHT = 1 shl 14

@Composable
fun GamepadScreen(
    client: OneControllClient,
    onExit: () -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val connected by client.connected.collectAsState()

    var layout by remember { mutableStateOf(GamepadLayout.PS5) }
    var gyroEnabled by remember { mutableStateOf(false) }
    var rumbleEnabled by remember { mutableStateOf(true) }

    // Live controller state (updated by multi-touch zones at up to 120Hz)
    var buttonMask by remember { mutableIntStateOf(0) }
    var ltValue by remember { mutableIntStateOf(0) }
    var rtValue by remember { mutableIntStateOf(0) }
    var lxNorm by remember { mutableFloatStateOf(0f) }
    var lyNorm by remember { mutableFloatStateOf(0f) }
    var rxNorm by remember { mutableFloatStateOf(0f) }
    var ryNorm by remember { mutableFloatStateOf(0f) }
    var gyroRx by remember { mutableFloatStateOf(0f) }
    var gyroRy by remember { mutableFloatStateOf(0f) }
    var rumbleStrength by remember { mutableFloatStateOf(0f) }

    BackHandler { onExit() }

    // Force Sensor Landscape + Keep Screen On while Gamepad is active
    DisposableEffect(Unit) {
        val activity = context as? Activity
        val prevOrient = activity?.requestedOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            client.setGamepadActive(false)
            activity?.requestedOrientation = prevOrient
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // Gyroscope sensor listener for micro-aiming on Right Stick
    DisposableEffect(gyroEnabled) {
        if (!gyroEnabled) {
            gyroRx = 0f
            gyroRy = 0f
            return@DisposableEffect onDispose {}
        }
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val gyro = sm?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        val listener = object : SensorEventListener {
            override fun onSensorChanged(ev: SensorEvent) {
                // Map yaw/pitch angular velocity to right-stick micro-offset
                val dx = (-ev.values[2] * 0.42f).coerceIn(-0.85f, 0.85f)
                val dy = (ev.values[0] * 0.42f).coerceIn(-0.85f, 0.85f)
                gyroRx = if (abs(dx) < 0.03f) 0f else dx
                gyroRy = if (abs(dy) < 0.03f) 0f else dy
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }
        if (gyro != null) {
            sm.registerListener(listener, gyro, SensorManager.SENSOR_DELAY_GAME)
        }
        onDispose {
            sm?.unregisterListener(listener)
            gyroRx = 0f
            gyroRy = 0f
        }
    }

    // PC Game Rumble -> Phone Vibrator
    val vibrator = remember(context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }
    LaunchedEffect(rumbleEnabled) {
        client.gamepadRumble.collect { (large, small) ->
            val combined = ((large * 0.7f + small * 0.3f) / 255f).coerceIn(0f, 1f)
            rumbleStrength = combined
            if (rumbleEnabled && vibrator != null && vibrator.hasVibrator()) {
                if (combined < 0.04f) {
                    vibrator.cancel()
                } else {
                    val amp = (combined * 255f).roundToInt().coerceIn(20, 255)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        vibrator.vibrate(VibrationEffect.createOneShot(90L, amp))
                    } else {
                        @Suppress("DEPRECATION")
                        vibrator.vibrate(90L)
                    }
                }
            }
        }
    }

    // 120Hz binary state transmission loop
    LaunchedEffect(connected, layout) {
        if (!connected) return@LaunchedEffect
        var lastHash = Int.MIN_VALUE
        var idleTicks = 0
        while (true) {
            val effRx = (rxNorm + gyroRx).coerceIn(-1f, 1f)
            val effRy = (ryNorm + gyroRy).coerceIn(-1f, 1f)
            val ilx = (lxNorm * 32767f).roundToInt().coerceIn(-32768, 32767)
            val ily = (lyNorm * 32767f).roundToInt().coerceIn(-32768, 32767)
            val irx = (effRx * 32767f).roundToInt().coerceIn(-32768, 32767)
            val iry = (effRy * 32767f).roundToInt().coerceIn(-32768, 32767)

            val h = (((((layout.modeId * 31 + buttonMask) * 31 + ltValue) * 31 + rtValue) * 31 + ilx) * 31 + ily) * 31 + irx * 17 + iry
            if (h != lastHash || idleTicks >= 12) {
                client.sendGamepadState(layout.modeId, buttonMask, ltValue, rtValue, ilx, ily, irx, iry)
                lastHash = h
                idleTicks = 0
            } else {
                idleTicks++
            }
            delay(8L) // ~120Hz loop
        }
    }

    fun setBit(bit: Int, down: Boolean) {
        if (down && (buttonMask and bit) == 0) {
            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
        buttonMask = if (down) (buttonMask or bit) else (buttonMask and bit.inv())
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0A0D12))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        // Top HUD Strip: Layout Switcher, Gyro, Rumble, Status & Exit
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Outlined.SportsEsports, contentDescription = null, tint = layout.accent, modifier = Modifier.size(18.dp))
                GamepadLayout.entries.forEach { item ->
                    val sel = layout == item
                    Surface(
                        onClick = { layout = item },
                        shape = CircleShape,
                        color = if (sel) item.accent.copy(alpha = 0.22f) else OneColors.Surface,
                        border = BorderStroke(1.dp, if (sel) item.accent else OneColors.BorderSubtle)
                    ) {
                        Text(
                            text = item.label,
                            fontSize = 11.5.sp,
                            fontWeight = if (sel) FontWeight.Bold else FontWeight.Medium,
                            color = if (sel) item.accent else OneColors.TextSecondary,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    onClick = { gyroEnabled = !gyroEnabled },
                    shape = CircleShape,
                    color = if (gyroEnabled) layout.accent.copy(alpha = 0.2f) else OneColors.Surface,
                    border = BorderStroke(1.dp, if (gyroEnabled) layout.accent else OneColors.BorderSubtle)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(Icons.Outlined.Sensors, contentDescription = null, tint = if (gyroEnabled) layout.accent else OneColors.TextMuted, modifier = Modifier.size(13.dp))
                        Text("Gyro", fontSize = 11.sp, color = if (gyroEnabled) layout.accent else OneColors.TextSecondary)
                    }
                }
                Surface(
                    onClick = { rumbleEnabled = !rumbleEnabled },
                    shape = CircleShape,
                    color = if (rumbleEnabled) layout.accent.copy(alpha = 0.2f) else OneColors.Surface,
                    border = BorderStroke(1.dp, if (rumbleEnabled) layout.accent else OneColors.BorderSubtle)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(Icons.Outlined.Vibration, contentDescription = null, tint = if (rumbleStrength > 0.1f) OneColors.Warning else if (rumbleEnabled) layout.accent else OneColors.TextMuted, modifier = Modifier.size(13.dp))
                        Text("Rumble", fontSize = 11.sp, color = if (rumbleEnabled) layout.accent else OneColors.TextSecondary)
                    }
                }
                Surface(
                    shape = CircleShape,
                    color = OneColors.Surface,
                    border = BorderStroke(1.dp, if (connected) OneColors.Success.copy(alpha = 0.5f) else OneColors.DangerBorder)
                ) {
                    Text(
                        text = if (connected) "120Hz LIVE" else "OFFLINE",
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        color = if (connected) OneColors.Success else OneColors.Danger,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
                Surface(
                    onClick = onExit,
                    shape = CircleShape,
                    color = OneColors.SurfaceHigh,
                    border = BorderStroke(1.dp, OneColors.BorderStrong)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(Icons.Outlined.Close, contentDescription = "Exit", tint = OneColors.TextPrimary, modifier = Modifier.size(13.dp))
                        Text("Exit", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                    }
                }
            }
        }

        // Shoulder Triggers & Bumpers Row
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                HoldShoulderButton(layout.lt, ltValue > 0, layout.accent, 82.dp) { down ->
                    if (down) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    ltValue = if (down) 255 else 0
                }
                HoldShoulderButton(layout.lb, (buttonMask and BTN_LB) != 0, layout.accent, 76.dp) { down ->
                    setBit(BTN_LB, down)
                }
            }

            // Center Menu / Home / Options Strip
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                HoldPillButton(layout.backLabel, (buttonMask and BTN_BACK) != 0, layout.accent) { setBit(BTN_BACK, it) }
                HoldPillButton(layout.homeLabel, (buttonMask and BTN_GUIDE) != 0, layout.accent) { setBit(BTN_GUIDE, it) }
                HoldPillButton(layout.startLabel, (buttonMask and BTN_START) != 0, layout.accent) { setBit(BTN_START, it) }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                HoldShoulderButton(layout.rb, (buttonMask and BTN_RB) != 0, layout.accent, 76.dp) { down ->
                    setBit(BTN_RB, down)
                }
                HoldShoulderButton(layout.rt, rtValue > 0, layout.accent, 82.dp) { down ->
                    if (down) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    rtValue = if (down) 255 else 0
                }
            }
        }

        // Main Ergonomic Dual-Stick + D-Pad + Face Buttons Deck
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = 6.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Left Side: D-Pad + Left Analog Stick (Xbox/Switch style or PS5 side-by-side)
            Row(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                DpadCluster(
                    accent = layout.accent,
                    mask = buttonMask,
                    onDpad = { u, d, l, r ->
                        var m = buttonMask and (BTN_DPAD_UP or BTN_DPAD_DOWN or BTN_DPAD_LEFT or BTN_DPAD_RIGHT).inv()
                        if (u) m = m or BTN_DPAD_UP
                        if (d) m = m or BTN_DPAD_DOWN
                        if (l) m = m or BTN_DPAD_LEFT
                        if (r) m = m or BTN_DPAD_RIGHT
                        if ((m and (BTN_DPAD_UP or BTN_DPAD_DOWN or BTN_DPAD_LEFT or BTN_DPAD_RIGHT)) !=
                            (buttonMask and (BTN_DPAD_UP or BTN_DPAD_DOWN or BTN_DPAD_LEFT or BTN_DPAD_RIGHT))
                        ) {
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        }
                        buttonMask = m
                    }
                )

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    AnalogThumbstick(
                        label = "L",
                        accent = layout.accent,
                        size = 128.dp,
                        onMove = { x, y ->
                            lxNorm = x
                            lyNorm = y
                        }
                    )
                    HoldPillButton("L3", (buttonMask and BTN_L3) != 0, layout.accent) { setBit(BTN_L3, it) }
                }
            }

            // Right Side: Right Analog Stick + 4 Action Face Buttons
            Row(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    AnalogThumbstick(
                        label = "R",
                        accent = layout.accent,
                        size = 128.dp,
                        onMove = { x, y ->
                            rxNorm = x
                            ryNorm = y
                        }
                    )
                    HoldPillButton("R3", (buttonMask and BTN_R3) != 0, layout.accent) { setBit(BTN_R3, it) }
                }

                FaceButtonDiamond(
                    layout = layout,
                    mask = buttonMask,
                    onButton = { bit, down -> setBit(bit, down) }
                )
            }
        }
    }
}

@Composable
private fun HoldShoulderButton(
    label: String,
    pressed: Boolean,
    accent: Color,
    width: Dp,
    onPressChange: (Boolean) -> Unit,
) {
    Box(
        modifier = Modifier
            .width(width)
            .height(38.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (pressed) accent.copy(alpha = 0.28f) else OneColors.Surface)
            .border(1.5.dp, if (pressed) accent else OneColors.BorderStrong, RoundedCornerShape(10.dp))
            .pointerInput(label) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    onPressChange(true)
                    while (true) {
                        val ev = awaitPointerEvent()
                        if (ev.changes.none { it.pressed }) {
                            onPressChange(false)
                            break
                        }
                        ev.changes.forEach { it.consume() }
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            color = if (pressed) accent else OneColors.TextPrimary
        )
    }
}

@Composable
private fun HoldPillButton(
    label: String,
    pressed: Boolean,
    accent: Color,
    onPressChange: (Boolean) -> Unit,
) {
    Box(
        modifier = Modifier
            .height(26.dp)
            .clip(CircleShape)
            .background(if (pressed) accent.copy(alpha = 0.28f) else OneColors.Surface)
            .border(1.dp, if (pressed) accent else OneColors.BorderSubtle, CircleShape)
            .pointerInput(label) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    onPressChange(true)
                    while (true) {
                        val ev = awaitPointerEvent()
                        if (ev.changes.none { it.pressed }) {
                            onPressChange(false)
                            break
                        }
                        ev.changes.forEach { it.consume() }
                    }
                }
            }
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (pressed) accent else OneColors.TextSecondary
        )
    }
}

@Composable
private fun AnalogThumbstick(
    label: String,
    accent: Color,
    size: Dp,
    onMove: (Float, Float) -> Unit,
) {
    val density = LocalDensity.current
    val radiusPx = with(density) { (size / 2).toPx() }
    val knobRadiusPx = radiusPx * 0.40f
    val maxTravel = (radiusPx - knobRadiusPx).coerceAtLeast(10f)

    var knobOffset by remember { mutableStateOf(Offset.Zero) }
    var active by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .size(size)
            .pointerInput(label) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val center = Offset(radiusPx, radiusPx)
                    active = true

                    fun update(pos: Offset) {
                        val delta = pos - center
                        val dist = hypot(delta.x, delta.y)
                        val clamped = if (dist > maxTravel) {
                            Offset(delta.x * (maxTravel / dist), delta.y * (maxTravel / dist))
                        } else {
                            delta
                        }
                        knobOffset = clamped
                        val nx = (clamped.x / maxTravel).coerceIn(-1f, 1f)
                        val ny = (-clamped.y / maxTravel).coerceIn(-1f, 1f) // +1 = UP for XInput
                        val mag = hypot(nx, ny)
                        if (mag < 0.08f) {
                            onMove(0f, 0f)
                        } else {
                            onMove(nx, ny)
                        }
                    }

                    update(down.position)
                    down.consume()

                    while (true) {
                        val ev = awaitPointerEvent()
                        val p = ev.changes.firstOrNull { it.id == down.id }
                        if (p == null || !p.pressed) {
                            active = false
                            knobOffset = Offset.Zero
                            onMove(0f, 0f)
                            break
                        }
                        update(p.position)
                        p.consume()
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val c = Offset(this.size.width / 2f, this.size.height / 2f)
            drawCircle(
                color = Color(0xFF141A23),
                radius = radiusPx,
                center = c
            )
            drawCircle(
                color = if (active) accent else Color(0xFF2B3544),
                radius = radiusPx - 2f,
                center = c,
                style = Stroke(width = if (active) 3.5f else 2f)
            )
            val knobCenter = c + knobOffset
            drawCircle(
                color = if (active) accent.copy(alpha = 0.25f) else Color(0xFF1E2633),
                radius = knobRadiusPx,
                center = knobCenter
            )
            drawCircle(
                color = if (active) accent else Color(0xFF475569),
                radius = knobRadiusPx,
                center = knobCenter,
                style = Stroke(width = 3f)
            )
        }
        Text(
            text = label,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            color = if (active) accent else OneColors.TextMuted
        )
    }
}

@Composable
private fun DpadCluster(
    accent: Color,
    mask: Int,
    onDpad: (Boolean, Boolean, Boolean, Boolean) -> Unit,
) {
    val size = 136.dp
    val density = LocalDensity.current
    val halfPx = with(density) { (size / 2).toPx() }

    Box(
        modifier = Modifier
            .size(size)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    fun eval(pos: Offset) {
                        val dx = pos.x - halfPx
                        val dy = pos.y - halfPx
                        val dead = halfPx * 0.22f
                        onDpad(dy < -dead, dy > dead, dx < -dead, dx > dead)
                    }
                    eval(down.position)
                    down.consume()
                    while (true) {
                        val ev = awaitPointerEvent()
                        val p = ev.changes.firstOrNull { it.id == down.id }
                        if (p == null || !p.pressed) {
                            onDpad(false, false, false, false)
                            break
                        }
                        eval(p.position)
                        p.consume()
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        val up = (mask and BTN_DPAD_UP) != 0
        val down = (mask and BTN_DPAD_DOWN) != 0
        val left = (mask and BTN_DPAD_LEFT) != 0
        val right = (mask and BTN_DPAD_RIGHT) != 0

        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            DpadKey("▲", up, accent)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                DpadKey("◀", left, accent)
                Box(Modifier.size(34.dp).clip(CircleShape).background(Color(0xFF141A23)))
                DpadKey("▶", right, accent)
            }
            DpadKey("▼", down, accent)
        }
    }
}

@Composable
private fun DpadKey(symbol: String, pressed: Boolean, accent: Color) {
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (pressed) accent.copy(alpha = 0.3f) else OneColors.Surface)
            .border(1.5.dp, if (pressed) accent else OneColors.BorderStrong, RoundedCornerShape(10.dp)),
        contentAlignment = Alignment.Center
    ) {
        Text(symbol, fontSize = 14.sp, color = if (pressed) accent else OneColors.TextPrimary, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun FaceButtonDiamond(
    layout: GamepadLayout,
    mask: Int,
    onButton: (Int, Boolean) -> Unit,
) {
    val southColor = when (layout) {
        GamepadLayout.PS5 -> Color(0xFF4EA8FF)
        GamepadLayout.XBOX -> Color(0xFF38D46A)
        GamepadLayout.NINTENDO -> Color(0xFFFFB020)
    }
    val eastColor = when (layout) {
        GamepadLayout.PS5 -> Color(0xFFFF5E6C)
        GamepadLayout.XBOX -> Color(0xFFFF5E6C)
        GamepadLayout.NINTENDO -> Color(0xFFFF4D5A)
    }
    val westColor = when (layout) {
        GamepadLayout.PS5 -> Color(0xFFE07AFF)
        GamepadLayout.XBOX -> Color(0xFF4EA8FF)
        GamepadLayout.NINTENDO -> Color(0xFF4EA8FF)
    }
    val northColor = when (layout) {
        GamepadLayout.PS5 -> Color(0xFF38D46A)
        GamepadLayout.XBOX -> Color(0xFFFFC83D)
        GamepadLayout.NINTENDO -> Color(0xFF38D46A)
    }

    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        FaceCircleButton(layout.north, (mask and BTN_NORTH) != 0, northColor) { onButton(BTN_NORTH, it) }
        Row(horizontalArrangement = Arrangement.spacedBy(38.dp), verticalAlignment = Alignment.CenterVertically) {
            FaceCircleButton(layout.west, (mask and BTN_WEST) != 0, westColor) { onButton(BTN_WEST, it) }
            FaceCircleButton(layout.east, (mask and BTN_EAST) != 0, eastColor) { onButton(BTN_EAST, it) }
        }
        FaceCircleButton(layout.south, (mask and BTN_SOUTH) != 0, southColor) { onButton(BTN_SOUTH, it) }
    }
}

@Composable
private fun FaceCircleButton(
    label: String,
    pressed: Boolean,
    tint: Color,
    onPressChange: (Boolean) -> Unit,
) {
    Box(
        modifier = Modifier
            .size(48.dp)
            .clip(CircleShape)
            .background(if (pressed) tint.copy(alpha = 0.35f) else OneColors.Surface)
            .border(2.dp, if (pressed) tint else tint.copy(alpha = 0.55f), CircleShape)
            .pointerInput(label) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    onPressChange(true)
                    while (true) {
                        val ev = awaitPointerEvent()
                        if (ev.changes.none { it.pressed }) {
                            onPressChange(false)
                            break
                        }
                        ev.changes.forEach { it.consume() }
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
            color = if (pressed) Color.White else tint
        )
    }
}
