package dev.onecontroll.phone.ui

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioAttributes
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.HapticFeedbackConstants
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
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
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.onecontroll.phone.net.OneControllClient
import dev.onecontroll.phone.theme.OneColors
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
    val scope = rememberCoroutineScope()
    val connected by client.connected.collectAsState()
    val prefs = remember { context.getSharedPreferences("onecontroll_gamepad_prefs", Context.MODE_PRIVATE) }

    var layout by remember {
        val saved = prefs.getString("layout", "PS5") ?: "PS5"
        mutableStateOf(GamepadLayout.entries.firstOrNull { it.name == saved } ?: GamepadLayout.PS5)
    }
    var nativeDs4 by remember { mutableStateOf(prefs.getBoolean("native_ds4", false)) }
    var gyroEnabled by remember { mutableStateOf(false) }
    var rumbleEnabled by remember { mutableStateOf(prefs.getBoolean("rumble_enabled", true)) }
    var editMode by remember { mutableStateOf(false) }
    var selectedCluster by remember { mutableStateOf("dpad") }
    var stickDeadzone by remember { mutableFloatStateOf(prefs.getFloat("stick_deadzone", 0.08f).coerceIn(0.03f, 0.25f)) }

    val clusterNames = remember {
        mapOf(
            "lt_lb" to "LT / LB",
            "rt_rb" to "RT / RB",
            "center" to "Menu Strip",
            "dpad" to "D-Pad",
            "lstick" to "Left Stick",
            "rstick" to "Right Stick",
            "face" to "Face Buttons",
        )
    }

    // Per-control independent offsets, scales, and opacities
    fun loadOff(key: String) = Offset(prefs.getFloat("${key}_x", 0f), prefs.getFloat("${key}_y", 0f))
    fun saveOff(key: String, o: Offset) {
        prefs.edit().putFloat("${key}_x", o.x).putFloat("${key}_y", o.y).apply()
    }
    fun loadScale(key: String) = prefs.getFloat("scale_$key", 1.0f).coerceIn(0.65f, 1.50f)
    fun saveScale(key: String, s: Float) {
        prefs.edit().putFloat("scale_$key", s).apply()
    }
    fun loadAlpha(key: String) = prefs.getFloat("alpha_$key", 1.0f).coerceIn(0.30f, 1.0f)
    fun saveAlpha(key: String, a: Float) {
        prefs.edit().putFloat("alpha_$key", a).apply()
    }

    var offLtLb by remember { mutableStateOf(loadOff("lt_lb")) }
    var offRtRb by remember { mutableStateOf(loadOff("rt_rb")) }
    var offCenter by remember { mutableStateOf(loadOff("center")) }
    var offDpad by remember { mutableStateOf(loadOff("dpad")) }
    var offLStick by remember { mutableStateOf(loadOff("lstick")) }
    var offRStick by remember { mutableStateOf(loadOff("rstick")) }
    var offFace by remember { mutableStateOf(loadOff("face")) }

    val scales = remember {
        mutableStateMapOf(
            "lt_lb" to loadScale("lt_lb"),
            "rt_rb" to loadScale("rt_rb"),
            "center" to loadScale("center"),
            "dpad" to loadScale("dpad"),
            "lstick" to loadScale("lstick"),
            "rstick" to loadScale("rstick"),
            "face" to loadScale("face"),
        )
    }
    val alphas = remember {
        mutableStateMapOf(
            "lt_lb" to loadAlpha("lt_lb"),
            "rt_rb" to loadAlpha("rt_rb"),
            "center" to loadAlpha("center"),
            "dpad" to loadAlpha("dpad"),
            "lstick" to loadAlpha("lstick"),
            "rstick" to loadAlpha("rstick"),
            "face" to loadAlpha("face"),
        )
    }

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

    BackHandler {
        if (editMode) editMode = false else onExit()
    }

    // Force Sensor Landscape + True Immersive Fullscreen (hide Android Status Bar & Nav Bar) + Keep Screen On
    DisposableEffect(Unit) {
        val activity = context as? Activity
        val window = activity?.window
        val prevOrient = activity?.requestedOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        val prevCutout = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && window != null) {
            window.attributes.layoutInDisplayCutoutMode
        } else 0

        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        if (window != null) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            val ctrl = WindowCompat.getInsetsController(window, view)
            ctrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            ctrl.hide(WindowInsetsCompat.Type.systemBars())
        }
        onDispose {
            client.setGamepadActive(false)
            activity?.requestedOrientation = prevOrient
            if (window != null) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    window.attributes = window.attributes.apply {
                        layoutInDisplayCutoutMode = prevCutout
                    }
                }
                WindowCompat.getInsetsController(window, view).show(WindowInsetsCompat.Type.systemBars())
            }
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
                val dx = (-ev.values[2] * 0.45f).coerceIn(-0.85f, 0.85f)
                val dy = (ev.values[0] * 0.45f).coerceIn(-0.85f, 0.85f)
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

    // PC Game Rumble -> Continuous Android VibrationEffect (works with Samsung/OneUI & held rumble)
    val vibrator = remember(context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    fun triggerPhoneRumble(amp255: Int, durationMs: Long = 2000L, loop: Boolean = true) {
        if (vibrator == null || !vibrator.hasVibrator()) return
        if (amp255 <= 10) {
            vibrator.cancel()
            return
        }
        val amp = amp255.coerceIn(25, 255)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val effect = if (loop) {
                VibrationEffect.createWaveform(longArrayOf(0L, durationMs), intArrayOf(0, amp), 0)
            } else {
                VibrationEffect.createOneShot(durationMs, amp)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val attrs = VibrationAttributes.Builder()
                    .setUsage(VibrationAttributes.USAGE_MEDIA)
                    .build()
                vibrator.vibrate(effect, attrs)
            } else {
                @Suppress("DEPRECATION")
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                @Suppress("DEPRECATION")
                vibrator.vibrate(effect, attrs)
            }
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(durationMs)
        }
    }

    DisposableEffect(Unit) {
        onDispose { vibrator?.cancel() }
    }

    LaunchedEffect(rumbleEnabled) {
        var safetyJob: Job? = null
        client.gamepadRumble.collect { (large, small) ->
            val combined = ((large * 0.7f + small * 0.3f) / 255f).coerceIn(0f, 1f)
            rumbleStrength = combined
            safetyJob?.cancel()
            if (!rumbleEnabled || combined < 0.04f) {
                vibrator?.cancel()
            } else {
                triggerPhoneRumble((combined * 255f).roundToInt(), 1800L, loop = true)
                safetyJob = scope.launch {
                    delay(1800L)
                    vibrator?.cancel()
                    rumbleStrength = 0f
                }
            }
        }
    }

    // 120Hz binary state transmission loop
    val effectiveModeId = if (layout == GamepadLayout.PS5 && nativeDs4) 3 else layout.modeId
    LaunchedEffect(connected, effectiveModeId) {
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

            val h = (((((effectiveModeId * 31 + buttonMask) * 31 + ltValue) * 31 + rtValue) * 31 + ilx) * 31 + ily) * 31 + irx * 17 + iry
            if (h != lastHash || idleTicks >= 12) {
                client.sendGamepadState(effectiveModeId, buttonMask, ltValue, rtValue, ilx, ily, irx, iry)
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
            .displayCutoutPadding()
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        // Top HUD Strip: Layout Switcher, Customize HUD, Gyro, Rumble, Status & Exit
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Outlined.SportsEsports, contentDescription = null, tint = layout.accent, modifier = Modifier.size(17.dp))
                GamepadLayout.entries.forEach { item ->
                    val sel = layout == item
                    Surface(
                        onClick = {
                            layout = item
                            prefs.edit().putString("layout", item.name).apply()
                        },
                        shape = CircleShape,
                        color = if (sel) item.accent.copy(alpha = 0.22f) else OneColors.Surface,
                        border = BorderStroke(1.dp, if (sel) item.accent else OneColors.BorderSubtle)
                    ) {
                        Text(
                            text = item.label,
                            fontSize = 11.sp,
                            fontWeight = if (sel) FontWeight.Bold else FontWeight.Medium,
                            color = if (sel) item.accent else OneColors.TextSecondary,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                        )
                    }
                }
                if (layout == GamepadLayout.PS5) {
                    Surface(
                        onClick = {
                            nativeDs4 = !nativeDs4
                            prefs.edit().putBoolean("native_ds4", nativeDs4).apply()
                        },
                        shape = CircleShape,
                        color = if (nativeDs4) layout.accent.copy(alpha = 0.22f) else OneColors.Surface,
                        border = BorderStroke(1.dp, if (nativeDs4) layout.accent else OneColors.BorderSubtle)
                    ) {
                        Text(
                            text = if (nativeDs4) "DS4 Native" else "XInput+Rumble",
                            fontSize = 10.5.sp,
                            color = if (nativeDs4) layout.accent else OneColors.TextSecondary,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    onClick = { editMode = !editMode },
                    shape = CircleShape,
                    color = if (editMode) OneColors.Warning.copy(alpha = 0.2f) else OneColors.Surface,
                    border = BorderStroke(1.dp, if (editMode) OneColors.Warning else OneColors.BorderSubtle)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(Icons.Outlined.Tune, contentDescription = null, tint = if (editMode) OneColors.Warning else OneColors.TextSecondary, modifier = Modifier.size(13.dp))
                        Text(if (editMode) "Done Edit" else "Edit HUD", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = if (editMode) OneColors.Warning else OneColors.TextSecondary)
                    }
                }
                Surface(
                    onClick = { gyroEnabled = !gyroEnabled },
                    shape = CircleShape,
                    color = if (gyroEnabled) layout.accent.copy(alpha = 0.2f) else OneColors.Surface,
                    border = BorderStroke(1.dp, if (gyroEnabled) layout.accent else OneColors.BorderSubtle)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Icon(Icons.Outlined.Sensors, contentDescription = null, tint = if (gyroEnabled) layout.accent else OneColors.TextMuted, modifier = Modifier.size(13.dp))
                        Text("Gyro", fontSize = 11.sp, color = if (gyroEnabled) layout.accent else OneColors.TextSecondary)
                    }
                }
                Surface(
                    onClick = {
                        rumbleEnabled = !rumbleEnabled
                        prefs.edit().putBoolean("rumble_enabled", rumbleEnabled).apply()
                        if (!rumbleEnabled) vibrator?.cancel()
                    },
                    shape = CircleShape,
                    color = if (rumbleEnabled) layout.accent.copy(alpha = 0.2f) else OneColors.Surface,
                    border = BorderStroke(1.dp, if (rumbleEnabled) layout.accent else OneColors.BorderSubtle)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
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
                        text = if (connected) "120Hz" else "OFFLINE",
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
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Icon(Icons.Outlined.Close, contentDescription = "Exit", tint = OneColors.TextPrimary, modifier = Modifier.size(13.dp))
                        Text("Exit", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                    }
                }
            }
        }

        // Expandable Per-Control HUD Customizer Bar
        AnimatedVisibility(visible = editMode) {
            val selName = clusterNames[selectedCluster] ?: "Control"
            val selScale = scales[selectedCluster] ?: 1.0f
            val selAlpha = alphas[selectedCluster] ?: 1.0f
            Surface(
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                shape = RoundedCornerShape(12.dp),
                color = OneColors.Surface,
                border = BorderStroke(1.dp, OneColors.Warning.copy(alpha = 0.5f))
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Surface(
                        shape = CircleShape,
                        color = layout.accent.copy(alpha = 0.18f),
                        border = BorderStroke(1.dp, layout.accent)
                    ) {
                        Text(
                            text = selName,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = layout.accent,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                        Text("Size ${(selScale * 100).roundToInt()}%", fontSize = 10.5.sp, color = OneColors.TextSecondary, modifier = Modifier.width(56.dp))
                        Slider(
                            value = selScale,
                            onValueChange = { scales[selectedCluster] = it },
                            onValueChangeFinished = { saveScale(selectedCluster, scales[selectedCluster] ?: 1.0f) },
                            valueRange = 0.65f..1.50f,
                            modifier = Modifier.weight(1f).height(22.dp)
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                        Text("Alpha ${(selAlpha * 100).roundToInt()}%", fontSize = 10.5.sp, color = OneColors.TextSecondary, modifier = Modifier.width(62.dp))
                        Slider(
                            value = selAlpha,
                            onValueChange = { alphas[selectedCluster] = it },
                            onValueChangeFinished = { saveAlpha(selectedCluster, alphas[selectedCluster] ?: 1.0f) },
                            valueRange = 0.30f..1.0f,
                            modifier = Modifier.weight(1f).height(22.dp)
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(0.85f)) {
                        Text("Dead ${(stickDeadzone * 100).roundToInt()}%", fontSize = 10.5.sp, color = OneColors.TextSecondary, modifier = Modifier.width(54.dp))
                        Slider(
                            value = stickDeadzone,
                            onValueChange = { stickDeadzone = it },
                            onValueChangeFinished = { prefs.edit().putFloat("stick_deadzone", stickDeadzone).apply() },
                            valueRange = 0.03f..0.25f,
                            modifier = Modifier.weight(1f).height(22.dp)
                        )
                    }
                    FilledTonalButton(
                        onClick = { triggerPhoneRumble(220, 260L, loop = false) },
                        modifier = Modifier.height(28.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) {
                        Text("Test Rumble", fontSize = 10.sp)
                    }
                    OutlinedButton(
                        onClick = {
                            offLtLb = Offset.Zero; saveOff("lt_lb", Offset.Zero)
                            offRtRb = Offset.Zero; saveOff("rt_rb", Offset.Zero)
                            offCenter = Offset.Zero; saveOff("center", Offset.Zero)
                            offDpad = Offset.Zero; saveOff("dpad", Offset.Zero)
                            offLStick = Offset.Zero; saveOff("lstick", Offset.Zero)
                            offRStick = Offset.Zero; saveOff("rstick", Offset.Zero)
                            offFace = Offset.Zero; saveOff("face", Offset.Zero)
                            clusterNames.keys.forEach { k ->
                                scales[k] = 1.0f; saveScale(k, 1.0f)
                                alphas[k] = 1.0f; saveAlpha(k, 1.0f)
                            }
                            stickDeadzone = 0.08f
                            prefs.edit().putFloat("stick_deadzone", 0.08f).apply()
                        },
                        modifier = Modifier.height(28.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                    ) {
                        Text("Reset All", fontSize = 10.sp)
                    }
                }
            }
        }

        // Shoulder Triggers & Bumpers Row (Each cluster independently draggable, scalable & opacity-tuned)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            val sLtLb = scales["lt_lb"] ?: 1.0f
            val aLtLb = alphas["lt_lb"] ?: 1.0f
            DraggableCluster("lt_lb", editMode, selectedCluster == "lt_lb", layout.accent, offLtLb, aLtLb, { selectedCluster = "lt_lb" }, { offLtLb += it }, { saveOff("lt_lb", offLtLb) }) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HoldShoulderButton(layout.lt, ltValue > 0, layout.accent, (80f * sLtLb).dp, (36f * sLtLb).dp, editMode) { down ->
                        if (down) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        ltValue = if (down) 255 else 0
                    }
                    HoldShoulderButton(layout.lb, (buttonMask and BTN_LB) != 0, layout.accent, (74f * sLtLb).dp, (36f * sLtLb).dp, editMode) { down ->
                        setBit(BTN_LB, down)
                    }
                }
            }

            val sCenter = scales["center"] ?: 1.0f
            val aCenter = alphas["center"] ?: 1.0f
            DraggableCluster("center", editMode, selectedCluster == "center", layout.accent, offCenter, aCenter, { selectedCluster = "center" }, { offCenter += it }, { saveOff("center", offCenter) }) {
                Row(horizontalArrangement = Arrangement.spacedBy((8f * sCenter).dp), verticalAlignment = Alignment.CenterVertically) {
                    HoldPillButton(layout.backLabel, (buttonMask and BTN_BACK) != 0, layout.accent, sCenter, editMode) { setBit(BTN_BACK, it) }
                    HoldPillButton(layout.homeLabel, (buttonMask and BTN_GUIDE) != 0, layout.accent, sCenter, editMode) { setBit(BTN_GUIDE, it) }
                    HoldPillButton(layout.startLabel, (buttonMask and BTN_START) != 0, layout.accent, sCenter, editMode) { setBit(BTN_START, it) }
                }
            }

            val sRtRb = scales["rt_rb"] ?: 1.0f
            val aRtRb = alphas["rt_rb"] ?: 1.0f
            DraggableCluster("rt_rb", editMode, selectedCluster == "rt_rb", layout.accent, offRtRb, aRtRb, { selectedCluster = "rt_rb" }, { offRtRb += it }, { saveOff("rt_rb", offRtRb) }) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HoldShoulderButton(layout.rb, (buttonMask and BTN_RB) != 0, layout.accent, (74f * sRtRb).dp, (36f * sRtRb).dp, editMode) { down ->
                        setBit(BTN_RB, down)
                    }
                    HoldShoulderButton(layout.rt, rtValue > 0, layout.accent, (80f * sRtRb).dp, (36f * sRtRb).dp, editMode) { down ->
                        if (down) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        rtValue = if (down) 255 else 0
                    }
                }
            }
        }

        // Main Ergonomic Dual-Stick + D-Pad + Face Buttons Deck (Each cluster individually draggable, scalable & opacity-tuned)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = 4.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val sDpad = scales["dpad"] ?: 1.0f
                val aDpad = alphas["dpad"] ?: 1.0f
                DraggableCluster("dpad", editMode, selectedCluster == "dpad", layout.accent, offDpad, aDpad, { selectedCluster = "dpad" }, { offDpad += it }, { saveOff("dpad", offDpad) }) {
                    DpadCluster(
                        accent = layout.accent,
                        mask = buttonMask,
                        scale = sDpad,
                        editMode = editMode,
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
                }

                val sLStick = scales["lstick"] ?: 1.0f
                val aLStick = alphas["lstick"] ?: 1.0f
                DraggableCluster("lstick", editMode, selectedCluster == "lstick", layout.accent, offLStick, aLStick, { selectedCluster = "lstick" }, { offLStick += it }, { saveOff("lstick", offLStick) }) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        AnalogThumbstick(
                            label = "L",
                            accent = layout.accent,
                            size = (126f * sLStick).dp,
                            deadzone = stickDeadzone,
                            editMode = editMode,
                            onMove = { x, y ->
                                lxNorm = x
                                lyNorm = y
                            }
                        )
                        HoldPillButton("L3", (buttonMask and BTN_L3) != 0, layout.accent, sLStick, editMode) { setBit(BTN_L3, it) }
                    }
                }
            }

            Row(
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val sRStick = scales["rstick"] ?: 1.0f
                val aRStick = alphas["rstick"] ?: 1.0f
                DraggableCluster("rstick", editMode, selectedCluster == "rstick", layout.accent, offRStick, aRStick, { selectedCluster = "rstick" }, { offRStick += it }, { saveOff("rstick", offRStick) }) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        AnalogThumbstick(
                            label = "R",
                            accent = layout.accent,
                            size = (126f * sRStick).dp,
                            deadzone = stickDeadzone,
                            editMode = editMode,
                            onMove = { x, y ->
                                rxNorm = x
                                ryNorm = y
                            }
                        )
                        HoldPillButton("R3", (buttonMask and BTN_R3) != 0, layout.accent, sRStick, editMode) { setBit(BTN_R3, it) }
                    }
                }

                val sFace = scales["face"] ?: 1.0f
                val aFace = alphas["face"] ?: 1.0f
                DraggableCluster("face", editMode, selectedCluster == "face", layout.accent, offFace, aFace, { selectedCluster = "face" }, { offFace += it }, { saveOff("face", offFace) }) {
                    FaceButtonDiamond(
                        layout = layout,
                        mask = buttonMask,
                        scale = sFace,
                        editMode = editMode,
                        onButton = { bit, down -> setBit(bit, down) }
                    )
                }
            }
        }
    }
}

@Composable
private fun DraggableCluster(
    key: String,
    editMode: Boolean,
    selected: Boolean,
    accent: Color,
    offset: Offset,
    clusterAlpha: Float,
    onSelect: () -> Unit,
    onDragDelta: (Offset) -> Unit,
    onDragEnd: () -> Unit,
    content: @Composable () -> Unit,
) {
    Box(
        modifier = Modifier
            .offset { IntOffset(offset.x.roundToInt(), offset.y.roundToInt()) }
            .alpha(clusterAlpha)
            .then(
                if (editMode) {
                    val borderCol = if (selected) accent else OneColors.Warning.copy(alpha = 0.55f)
                    Modifier
                        .border(if (selected) 2.dp else 1.dp, borderCol, RoundedCornerShape(14.dp))
                        .background(borderCol.copy(alpha = if (selected) 0.12f else 0.04f), RoundedCornerShape(14.dp))
                        .padding(4.dp)
                        .pointerInput(key) {
                            detectDragGestures(
                                onDragStart = { onSelect() },
                                onDrag = { change, dragAmount ->
                                    change.consume()
                                    onDragDelta(dragAmount)
                                },
                                onDragEnd = onDragEnd,
                                onDragCancel = onDragEnd
                            )
                        }
                        .pointerInput("tap_$key") {
                            awaitEachGesture {
                                awaitFirstDown(requireUnconsumed = false)
                                onSelect()
                            }
                        }
                } else {
                    Modifier
                }
            )
    ) {
        content()
    }
}

@Composable
private fun HoldShoulderButton(
    label: String,
    pressed: Boolean,
    accent: Color,
    width: Dp,
    height: Dp,
    editMode: Boolean,
    onPressChange: (Boolean) -> Unit,
) {
    Box(
        modifier = Modifier
            .width(width)
            .height(height)
            .clip(RoundedCornerShape(10.dp))
            .background(if (pressed) accent.copy(alpha = 0.28f) else OneColors.Surface)
            .border(1.5.dp, if (pressed) accent else OneColors.BorderStrong, RoundedCornerShape(10.dp))
            .then(
                if (editMode) Modifier else Modifier.pointerInput(label) {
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
            ),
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
    scale: Float = 1.0f,
    editMode: Boolean,
    onPressChange: (Boolean) -> Unit,
) {
    Box(
        modifier = Modifier
            .height((26f * scale).dp)
            .clip(CircleShape)
            .background(if (pressed) accent.copy(alpha = 0.28f) else OneColors.Surface)
            .border(1.dp, if (pressed) accent else OneColors.BorderSubtle, CircleShape)
            .then(
                if (editMode) Modifier else Modifier.pointerInput(label) {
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
            )
            .padding(horizontal = (12f * scale).dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            fontSize = (10.5f * scale.coerceIn(0.8f, 1.3f)).sp,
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
    deadzone: Float,
    editMode: Boolean,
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
            .then(
                if (editMode) Modifier else Modifier.pointerInput(label, size, deadzone) {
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
                            val ny = (-clamped.y / maxTravel).coerceIn(-1f, 1f)
                            val mag = hypot(nx, ny)
                            if (mag < deadzone) {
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
                }
            ),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val c = Offset(this.size.width / 2f, this.size.height / 2f)
            drawCircle(color = Color(0xFF141A23), radius = radiusPx, center = c)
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
    scale: Float,
    editMode: Boolean,
    onDpad: (Boolean, Boolean, Boolean, Boolean) -> Unit,
) {
    val size = (134f * scale).dp
    val keySize = (39f * scale).dp
    val density = LocalDensity.current
    val halfPx = with(density) { (size / 2).toPx() }

    Box(
        modifier = Modifier
            .size(size)
            .then(
                if (editMode) Modifier else Modifier.pointerInput(scale) {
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
                }
            ),
        contentAlignment = Alignment.Center
    ) {
        val up = (mask and BTN_DPAD_UP) != 0
        val down = (mask and BTN_DPAD_DOWN) != 0
        val left = (mask and BTN_DPAD_LEFT) != 0
        val right = (mask and BTN_DPAD_RIGHT) != 0

        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
            DpadKey("▲", up, accent, keySize)
            Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
                DpadKey("◀", left, accent, keySize)
                Box(Modifier.size((32f * scale).dp).clip(CircleShape).background(Color(0xFF141A23)))
                DpadKey("▶", right, accent, keySize)
            }
            DpadKey("▼", down, accent, keySize)
        }
    }
}

@Composable
private fun DpadKey(symbol: String, pressed: Boolean, accent: Color, keySize: Dp) {
    Box(
        modifier = Modifier
            .size(keySize)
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
    scale: Float,
    editMode: Boolean,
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
    val btnSize = (46f * scale).dp

    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        FaceCircleButton(layout.north, (mask and BTN_NORTH) != 0, northColor, btnSize, editMode) { onButton(BTN_NORTH, it) }
        Row(horizontalArrangement = Arrangement.spacedBy((36f * scale).dp), verticalAlignment = Alignment.CenterVertically) {
            FaceCircleButton(layout.west, (mask and BTN_WEST) != 0, westColor, btnSize, editMode) { onButton(BTN_WEST, it) }
            FaceCircleButton(layout.east, (mask and BTN_EAST) != 0, eastColor, btnSize, editMode) { onButton(BTN_EAST, it) }
        }
        FaceCircleButton(layout.south, (mask and BTN_SOUTH) != 0, southColor, btnSize, editMode) { onButton(BTN_SOUTH, it) }
    }
}

@Composable
private fun FaceCircleButton(
    label: String,
    pressed: Boolean,
    tint: Color,
    btnSize: Dp,
    editMode: Boolean,
    onPressChange: (Boolean) -> Unit,
) {
    Box(
        modifier = Modifier
            .size(btnSize)
            .clip(CircleShape)
            .background(if (pressed) tint.copy(alpha = 0.35f) else OneColors.Surface)
            .border(2.dp, if (pressed) tint else tint.copy(alpha = 0.55f), CircleShape)
            .then(
                if (editMode) Modifier else Modifier.pointerInput(label) {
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
            ),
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
