package dev.onecontroll.phone.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.media.projection.MediaProjectionManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.onecontroll.phone.net.DiscoveredPc
import dev.onecontroll.phone.net.OneControllClient
import dev.onecontroll.phone.service.OneControllSession
import dev.onecontroll.phone.theme.OneColors
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

enum class PhoneTab(val label: String) {
    Touchpad("Touchpad"),
    Screen("Screen"),
    Media("Mic/Cam"),
    Stats("Stats"),
    AiCoding("AI Coding"),
    AudioMixer("Audio Mixer"),
    Clipboard("Clipboard & Alerts"),
    Files("Files"),
    MacroPad("Macro Pad"),
    Gamepad("Gamepad"),
    Connect("Connect"),
    Settings("Settings"),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OneControllApp() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val client = remember { OneControllSession.client(context) }
    val micStreamer = remember { OneControllSession.mic(context) }
    val snackbarHostState = remember { SnackbarHostState() }

    val connected by client.connected.collectAsState()
    val pcName by client.pcName.collectAsState()
    val transportMode by client.transportMode.collectAsState()
    val aiApprovals by client.aiApprovals.collectAsState()
    var activeTab by remember { mutableStateOf(if (connected) PhoneTab.Touchpad else PhoneTab.Connect) }
    var previousTab by remember { mutableStateOf(PhoneTab.Touchpad) }
    var statsFullscreen by remember { mutableStateOf(false) }
    var screenFullscreen by remember { mutableStateOf(false) }
    var macroFullscreen by remember { mutableStateOf(false) }
    var screenMonitorIndex by remember { mutableIntStateOf(0) }

    // Keep foreground service running whenever connected so everything stays alive in background
    LaunchedEffect(connected) {
        if (connected) {
            OneControllSession.ensureForegroundService(context)
            if (activeTab == PhoneTab.Connect) {
                activeTab = PhoneTab.Touchpad
            }
        }
    }

    LaunchedEffect(Unit) {
        client.toasts.collect { msg ->
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(msg, duration = SnackbarDuration.Short)
        }
    }

    val remoteProjectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        val data = res.data
        if (res.resultCode == Activity.RESULT_OK && data != null) {
            OneControllSession.startPhoneMirror(context, res.resultCode, data)
        }
    }

    LaunchedEffect(Unit) {
        client.remoteMirrorRequest.collect { cfg ->
            val streamer = OneControllSession.screenMirror(context)
            streamer.configure(cfg.maxHeight, cfg.fps)
            if (cfg.enabled && !OneControllSession.phoneMirrorActive.value) {
                val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
                if (mgr != null) {
                    remoteProjectionLauncher.launch(mgr.createScreenCaptureIntent())
                }
            } else if (!cfg.enabled && OneControllSession.phoneMirrorActive.value) {
                OneControllSession.stopPhoneMirror(context)
            }
        }
    }

    LaunchedEffect(Unit) {
        client.clipboardFromPc.collect { clipText ->
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("OneControll", clipText))
        }
    }

    LaunchedEffect(Unit) {
        client.themeSyncEvents.collect { (t, a, l) ->
            val appPrefs = context.getSharedPreferences("onecontroll_prefs", Context.MODE_PRIVATE)
            if (appPrefs.getBoolean("sync_theme_to_pc", false)) {
                dev.onecontroll.phone.theme.OneColors.saveAndApply(context, t, a, l)
                context.getSharedPreferences("onecontroll_stats_prefs", Context.MODE_PRIVATE)
                    .edit()
                    .putString("accent_id", a)
                    .apply()
            }
        }
    }

    if (statsFullscreen && activeTab == PhoneTab.Stats) {
        StatsScreen(
            client = client,
            fullscreen = true,
            onToggleFullscreen = { statsFullscreen = it }
        )
        return
    }

    if (screenFullscreen && activeTab == PhoneTab.Screen) {
        ScreenScreen(
            client = client,
            fullscreen = true,
            onToggleFullscreen = { screenFullscreen = it },
            monitorIndex = screenMonitorIndex,
            onMonitorIndexChange = { screenMonitorIndex = it },
        )
        return
    }

    if (macroFullscreen && activeTab == PhoneTab.MacroPad) {
        MacroPadScreen(
            client = client,
            fullscreen = true,
            onToggleFullscreen = { macroFullscreen = it },
        )
        return
    }
    if (activeTab == PhoneTab.Gamepad) {
        GamepadScreen(
            client = client,
            onExit = { activeTab = previousTab },
        )
        return
    }

    val drawerState = rememberDrawerState(DrawerValue.Closed)

    BackHandler(enabled = drawerState.isOpen) {
        scope.launch { drawerState.close() }
    }
    BackHandler(enabled = !drawerState.isOpen && activeTab == PhoneTab.Settings) {
        activeTab = previousTab
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = drawerState.isOpen || (activeTab != PhoneTab.Touchpad && activeTab != PhoneTab.Screen),
        drawerContent = {
            ModalDrawerSheet(
                drawerContainerColor = OneColors.Bar,
                drawerContentColor = OneColors.TextPrimary,
                modifier = Modifier.width(288.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxHeight()
                        .padding(horizontal = 14.dp, vertical = 18.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    // Drawer Brand Header
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(OneColors.AccentContainer)
                                .border(1.dp, OneColors.AccentBorder, RoundedCornerShape(8.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(10.dp)
                                    .clip(CircleShape)
                                    .background(OneColors.Accent)
                            )
                        }
                        Column(Modifier.weight(1f)) {
                            Text("MightyControl", fontWeight = FontWeight.Bold, fontSize = 17.sp, color = OneColors.TextPrimary)
                            Text(
                                if (connected) "Connected · ${pcName.ifBlank { "PC" }}" else "Not connected",
                                fontSize = 12.sp,
                                color = if (connected) OneColors.Accent else OneColors.TextMuted
                            )
                        }
                        IconButton(
                            onClick = { scope.launch { drawerState.close() } },
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(Icons.Outlined.Close, contentDescription = "Close menu", tint = OneColors.TextSecondary, modifier = Modifier.size(18.dp))
                        }
                    }

                    HorizontalDivider(color = OneColors.BorderSubtle, modifier = Modifier.padding(vertical = 8.dp))

                    Text(
                        "Tools & Extras",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = OneColors.TextMuted,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                    )

                    val drawerColors = NavigationDrawerItemDefaults.colors(
                        selectedContainerColor = OneColors.AccentContainer,
                        selectedIconColor = OneColors.Accent,
                        selectedTextColor = OneColors.TextPrimary,
                        unselectedContainerColor = androidx.compose.ui.graphics.Color.Transparent,
                        unselectedIconColor = OneColors.TextSecondary,
                        unselectedTextColor = OneColors.TextPrimary,
                    )

                    NavigationDrawerItem(
                        label = { Text("File Share", fontWeight = FontWeight.Medium) },
                        selected = activeTab == PhoneTab.Files,
                        onClick = {
                            activeTab = PhoneTab.Files
                            if (connected) scope.launch { client.refreshFiles() }
                            scope.launch { drawerState.close() }
                        },
                        icon = { Icon(Icons.Outlined.Folder, contentDescription = null) },
                        colors = drawerColors,
                        shape = RoundedCornerShape(12.dp)
                    )
                    NavigationDrawerItem(
                        label = {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("AI Coding & Approvals", fontWeight = FontWeight.Medium)
                                if (aiApprovals.isNotEmpty()) {
                                    Surface(
                                        shape = CircleShape,
                                        color = OneColors.Warning
                                    ) {
                                        Text(
                                            "${aiApprovals.size}",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = OneColors.TextOnAccent,
                                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 1.dp)
                                        )
                                    }
                                }
                            }
                        },
                        selected = activeTab == PhoneTab.AiCoding,
                        onClick = {
                            activeTab = PhoneTab.AiCoding
                            if (connected) client.requestAiCoding()
                            scope.launch { drawerState.close() }
                        },
                        icon = { Icon(Icons.Outlined.Code, contentDescription = null) },
                        colors = drawerColors,
                        shape = RoundedCornerShape(12.dp)
                    )
                    NavigationDrawerItem(
                        label = { Text("Clipboard & Alerts", fontWeight = FontWeight.Medium) },
                        selected = activeTab == PhoneTab.Clipboard,
                        onClick = {
                            activeTab = PhoneTab.Clipboard
                            if (connected) {
                                client.requestClipboardHistory()
                                client.requestNotifications()
                            }
                            scope.launch { drawerState.close() }
                        },
                        icon = { Icon(Icons.Outlined.Notifications, contentDescription = null) },
                        colors = drawerColors,
                        shape = RoundedCornerShape(12.dp)
                    )
                    NavigationDrawerItem(
                        label = { Text("Gamepad Controller", fontWeight = FontWeight.Medium) },
                        selected = activeTab == PhoneTab.Gamepad,
                        onClick = {
                            if (activeTab != PhoneTab.Gamepad) previousTab = activeTab
                            activeTab = PhoneTab.Gamepad
                            scope.launch { drawerState.close() }
                        },
                        icon = { Icon(Icons.Outlined.SportsEsports, contentDescription = null) },
                        colors = drawerColors,
                        shape = RoundedCornerShape(12.dp)
                    )
                    NavigationDrawerItem(
                        label = { Text("Macro Pad & Commands", fontWeight = FontWeight.Medium) },
                        selected = activeTab == PhoneTab.MacroPad,
                        onClick = {
                            activeTab = PhoneTab.MacroPad
                            if (connected) client.requestCommands()
                            scope.launch { drawerState.close() }
                        },
                        icon = { Icon(Icons.Outlined.GridView, contentDescription = null) },
                        colors = drawerColors,
                        shape = RoundedCornerShape(12.dp)
                    )
                    NavigationDrawerItem(
                        label = { Text("Connect & Devices", fontWeight = FontWeight.Medium) },
                        selected = activeTab == PhoneTab.Connect,
                        onClick = {
                            activeTab = PhoneTab.Connect
                            scope.launch { drawerState.close() }
                        },
                        icon = { Icon(Icons.Outlined.Devices, contentDescription = null) },
                        colors = drawerColors,
                        shape = RoundedCornerShape(12.dp)
                    )

                    Spacer(Modifier.weight(1f))

                    if (connected) {
                        HorizontalDivider(color = OneColors.BorderSubtle, modifier = Modifier.padding(vertical = 6.dp))
                        NavigationDrawerItem(
                            label = { Text("Disconnect", color = OneColors.Danger, fontWeight = FontWeight.Medium) },
                            selected = false,
                            onClick = {
                                OneControllSession.disconnectAll(context)
                                activeTab = PhoneTab.Connect
                                scope.launch { drawerState.close() }
                            },
                            icon = { Icon(Icons.Outlined.PowerSettingsNew, contentDescription = null, tint = OneColors.Danger) },
                            colors = drawerColors,
                            shape = RoundedCornerShape(12.dp)
                        )
                    }
                }
            }
        }
    ) {
        Scaffold(
            containerColor = OneColors.Canvas,
            snackbarHost = {
                SnackbarHost(snackbarHostState) { data ->
                    Snackbar(
                        snackbarData = data,
                        containerColor = OneColors.SurfaceHigh,
                        contentColor = OneColors.TextPrimary,
                        shape = RoundedCornerShape(10.dp),
                    )
                }
            },
            topBar = {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = OneColors.Bar,
                        titleContentColor = OneColors.TextPrimary,
                    ),
                    navigationIcon = {
                        IconButton(onClick = { scope.launch { drawerState.open() } }) {
                            Icon(
                                Icons.Outlined.Menu,
                                contentDescription = "Open menu",
                                tint = OneColors.TextPrimary
                            )
                        }
                    },
                    title = {
                        Text(
                            text = when (activeTab) {
                                PhoneTab.AiCoding -> "AI Coding"
                                PhoneTab.AudioMixer -> "Audio Mixer"
                                PhoneTab.Clipboard -> "Clipboard & Alerts"
                                PhoneTab.Files -> "File Share"
                                PhoneTab.MacroPad -> "Macro Pad"
                                PhoneTab.Gamepad -> "Gamepad"
                                PhoneTab.Connect -> "Connect"
                                PhoneTab.Settings -> "Settings"
                                else -> "MightyControl"
                            },
                            fontWeight = FontWeight.Bold,
                            fontSize = 17.sp,
                        )
                    },
                    actions = {
                        Surface(
                            onClick = {
                                activeTab = if (activeTab == PhoneTab.Connect && connected) PhoneTab.Touchpad else PhoneTab.Connect
                            },
                            shape = CircleShape,
                            color = if (connected) OneColors.SuccessBg else OneColors.SurfaceHigh,
                            border = BorderStroke(1.dp, if (connected) ColorSuccessBorder else OneColors.BorderStrong),
                            modifier = Modifier.padding(end = 4.dp)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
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
                                    text = if (connected) "${pcName.ifBlank { "PC" }} · $transportMode" else "Pair PC",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (connected) ColorSuccessText else OneColors.TextPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        IconButton(
                            onClick = {
                                if (activeTab == PhoneTab.Settings) {
                                    activeTab = previousTab
                                } else {
                                    previousTab = activeTab
                                    activeTab = PhoneTab.Settings
                                }
                            },
                            modifier = Modifier.padding(end = 4.dp)
                        ) {
                            Icon(
                                Icons.Outlined.Settings,
                                contentDescription = "Settings",
                                tint = if (activeTab == PhoneTab.Settings) OneColors.Accent else OneColors.TextSecondary
                            )
                        }
                    }
                )
            },
            bottomBar = {
                NavigationBar(
                    containerColor = OneColors.Bar,
                    tonalElevation = 0.dp
                ) {
                    val navItems = listOf(
                        Triple(PhoneTab.Touchpad, "Touchpad", Icons.Outlined.TouchApp),
                        Triple(PhoneTab.Screen, "Screen", Icons.Outlined.DesktopWindows),
                        Triple(PhoneTab.Media, "Mic/Cam", Icons.Outlined.Videocam),
                        Triple(PhoneTab.Stats, "Stats", Icons.Outlined.DonutLarge),
                    )
                    navItems.forEach { (tab, label, icon) ->
                        NavigationBarItem(
                            selected = activeTab == tab,
                            onClick = { activeTab = tab },
                            icon = { Icon(icon, contentDescription = label) },
                            label = { Text(label, fontSize = 11.5.sp, maxLines = 1) },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = OneColors.Accent,
                                selectedTextColor = OneColors.TextPrimary,
                                indicatorColor = OneColors.AccentContainer,
                                unselectedIconColor = OneColors.TextMuted,
                                unselectedTextColor = OneColors.TextMuted,
                            )
                        )
                    }
                }
            }
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .background(OneColors.Canvas)
            ) {
                when (activeTab) {
                    PhoneTab.Connect -> ConnectScreen(client)
                    PhoneTab.Touchpad -> TouchpadScreen(client)
                    PhoneTab.Screen -> ScreenScreen(
                        client = client,
                        fullscreen = false,
                        onToggleFullscreen = { screenFullscreen = it },
                        monitorIndex = screenMonitorIndex,
                        onMonitorIndexChange = { screenMonitorIndex = it },
                    )
                    PhoneTab.Media -> MediaScreen(client, micStreamer)
                    PhoneTab.Stats -> StatsScreen(client, fullscreen = false, onToggleFullscreen = { statsFullscreen = it })
                    PhoneTab.AiCoding -> AiCodingScreen(client)
                    PhoneTab.AudioMixer -> AudioMixerScreen(client)
                    PhoneTab.Clipboard -> ClipboardAndAlertsScreen(client)
                    PhoneTab.Files -> FilesScreen(client)
                    PhoneTab.MacroPad -> MacroPadScreen(
                        client = client,
                        fullscreen = false,
                        onToggleFullscreen = { macroFullscreen = it },
                    )
                    PhoneTab.Gamepad -> GamepadScreen(client = client, onExit = { activeTab = previousTab })
                    PhoneTab.Settings -> SettingsScreen(client = client, onClose = { activeTab = previousTab })
                }
            }
        }
    }
}

private val ColorSuccessBorder = androidx.compose.ui.graphics.Color(0xFF1C4A2F)
private val ColorSuccessText = androidx.compose.ui.graphics.Color(0xFF86EFAC)

@Composable
fun ConnectScreen(client: OneControllClient) {
    val scope = rememberCoroutineScope()
    val savedPcs by client.savedPcs.collectAsState()
    val connected by client.connected.collectAsState()
    var scanning by remember { mutableStateOf(false) }
    var discovered by remember { mutableStateOf<List<DiscoveredPc>>(emptyList()) }

    var hostIp by remember { mutableStateOf(savedPcs.firstOrNull()?.ip ?: "") }
    var hostPort by remember { mutableStateOf("7878") }
    var pin by remember { mutableStateOf("") }
    var deviceName by remember { mutableStateOf(Build.MODEL ?: "Android Phone") }
    var pairing by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        if (connected) {
            val ctx = LocalContext.current
            val mirrorActive by OneControllSession.phoneMirrorActive.collectAsState()
            val mirrorFps by remember(ctx) { OneControllSession.screenMirror(ctx).fps }.collectAsState()
            val projectionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.StartActivityForResult()
            ) { res ->
                val data = res.data
                if (res.resultCode == Activity.RESULT_OK && data != null) {
                    OneControllSession.startPhoneMirror(ctx, res.resultCode, data)
                }
            }

            val fastTouchEnabled by dev.onecontroll.phone.service.OneControllAccessibilityService.enabled.collectAsState()

            TonalCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f).padding(end = 10.dp)) {
                        Text(
                            "Cast Phone Screen to PC",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = OneColors.TextPrimary
                        )
                        Text(
                            if (mirrorActive) "Streaming live @ $mirrorFps FPS (WebSocket)"
                            else "Stream phone display at 15/30/60 FPS to PC",
                            fontSize = 12.sp,
                            color = if (mirrorActive) OneColors.Accent else OneColors.TextSecondary
                        )
                    }
                    Button(
                        onClick = {
                            if (mirrorActive) {
                                OneControllSession.stopPhoneMirror(ctx)
                            } else {
                                val mgr = ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
                                if (mgr != null) {
                                    projectionLauncher.launch(mgr.createScreenCaptureIntent())
                                }
                            }
                        },
                        modifier = Modifier.height(42.dp),
                        shape = CircleShape,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (mirrorActive) OneColors.Danger else OneColors.Accent,
                            contentColor = OneColors.TextOnAccent
                        )
                    ) {
                        Text(
                            if (mirrorActive) "Stop Cast" else "Start Cast",
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
                HorizontalDivider(color = OneColors.BorderSubtle)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(
                            "Fast Touch (<5ms PC Input)",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = OneColors.TextPrimary
                        )
                        Text(
                            if (fastTouchEnabled) "Active via Accessibility · instant tap & swipe"
                            else "Enable MightyControl Fast Touch in Accessibility for zero-lag clicks",
                            fontSize = 11.5.sp,
                            color = if (fastTouchEnabled) OneColors.Success else OneColors.TextMuted
                        )
                    }
                    OutlinedButton(
                        onClick = { dev.onecontroll.phone.service.OneControllAccessibilityService.openSettings(ctx) },
                        modifier = Modifier.height(34.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                        shape = CircleShape,
                        border = BorderStroke(1.dp, if (fastTouchEnabled) OneColors.Success else OneColors.BorderStrong)
                    ) {
                        Text(
                            if (fastTouchEnabled) "Enabled" else "Enable",
                            fontSize = 11.5.sp,
                            color = if (fastTouchEnabled) OneColors.Success else OneColors.TextPrimary
                        )
                    }
                }
            }

            OutlinedButton(
                onClick = { OneControllSession.disconnectAll(ctx) },
                modifier = Modifier.fillMaxWidth().height(48.dp),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = OneColors.Danger),
                border = BorderStroke(1.dp, OneColors.DangerBorder)
            ) {
                Text("Disconnect & Stop All", fontWeight = FontWeight.SemiBold)
            }
        }

        // Wi-Fi Discovery Card
        TonalCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Find your PC", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                    Text("Same local Wi-Fi network", fontSize = 12.5.sp, color = OneColors.TextSecondary)
                }
                Button(
                    onClick = {
                        scanning = true
                        scope.launch {
                            discovered = client.discoverPcs()
                            scanning = false
                        }
                    },
                    enabled = !scanning,
                    modifier = Modifier.height(48.dp),
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(containerColor = OneColors.Accent, contentColor = OneColors.TextOnAccent)
                ) {
                    Text(if (scanning) "Scanning..." else "Scan Wi-Fi", fontWeight = FontWeight.SemiBold)
                }
            }

            if (discovered.isEmpty()) {
                Text(
                    "Tap Scan Wi-Fi to detect running OneControll Windows hosts automatically, or enter your PC's IP below.",
                    fontSize = 12.5.sp,
                    color = OneColors.TextMuted
                )
            } else {
                discovered.forEach { pc ->
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = OneColors.Canvas,
                        border = BorderStroke(1.dp, OneColors.AccentBorder),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column {
                                Text(pc.pcName, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                                Text("${pc.ip}:${pc.port}", fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = OneColors.TextMuted)
                            }
                            FilledTonalButton(
                                onClick = {
                                    hostIp = pc.ip
                                    hostPort = pc.port.toString()
                                },
                                modifier = Modifier.height(40.dp)
                            ) {
                                Text("Use")
                            }
                        }
                    }
                }
            }
        }

        // Saved PCs Card (with Smart USB -> Wi-Fi/Tailscale Connect + Wake-on-LAN)
        if (savedPcs.isNotEmpty()) {
            TonalCard {
                Text("Saved PCs", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                savedPcs.forEach { pc ->
                    var macInput by remember(pc.token, pc.mac) { mutableStateOf(pc.mac) }
                    var showWolEdit by remember { mutableStateOf(false) }

                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = OneColors.Canvas,
                        border = BorderStroke(1.dp, OneColors.BorderSubtle),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(pc.pcName, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                                    Text("${pc.ip}:${pc.port}", fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = OneColors.TextMuted)
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Button(
                                        onClick = { scope.launch { client.smartConnect(pc) } },
                                        modifier = Modifier.height(40.dp),
                                        colors = ButtonDefaults.buttonColors(containerColor = OneColors.Accent, contentColor = OneColors.TextOnAccent)
                                    ) {
                                        Text("Connect", fontWeight = FontWeight.SemiBold)
                                    }
                                    IconButton(onClick = {
                                        if (pc.mac.isNotBlank()) {
                                            scope.launch {
                                                val res = client.sendWakeOnLan(pc.mac)
                                                errorMsg = res.exceptionOrNull()?.message
                                            }
                                        } else {
                                            showWolEdit = !showWolEdit
                                        }
                                    }) {
                                        Icon(Icons.Outlined.PowerSettingsNew, contentDescription = "Wake on LAN", tint = if (pc.mac.isNotBlank()) OneColors.Accent else OneColors.TextMuted)
                                    }
                                    IconButton(onClick = { client.removeSavedPc(pc.token) }) {
                                        Icon(Icons.Outlined.Delete, contentDescription = "Forget", tint = OneColors.TextMuted)
                                    }
                                }
                            }
                            if (showWolEdit || pc.mac.isNotBlank()) {
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    OutlinedTextField(
                                        value = macInput,
                                        onValueChange = { macInput = it },
                                        label = { Text("WoL MAC (AA:BB:CC:DD:EE:FF)", fontSize = 11.5.sp) },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f)
                                    )
                                    OutlinedButton(
                                        onClick = {
                                            client.updatePcMac(pc.ip, pc.port, macInput)
                                            showWolEdit = false
                                        },
                                        modifier = Modifier.height(44.dp)
                                    ) { Text("Save MAC", fontSize = 11.5.sp) }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Pair with 6-digit PIN Card (with USB 127.0.0.1 & Tailscale quick-fill)
        TonalCard {
            Text("Pair with 6-digit PIN", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
            Text("Supports Local Wi-Fi, USB (127.0.0.1 via adb reverse), or Tailscale IP.", fontSize = 12.5.sp, color = OneColors.TextSecondary)

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = hostIp == "127.0.0.1",
                    onClick = { hostIp = "127.0.0.1" },
                    label = { Text("USB (127.0.0.1)", fontSize = 12.sp) }
                )
                FilterChip(
                    selected = hostIp.startsWith("100."),
                    onClick = { if (!hostIp.startsWith("100.")) hostIp = "100." },
                    label = { Text("Tailscale (100.x)", fontSize = 12.sp) }
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = hostIp,
                    onValueChange = { hostIp = it },
                    label = { Text("PC IP") },
                    singleLine = true,
                    modifier = Modifier.weight(2f)
                )
                OutlinedTextField(
                    value = hostPort,
                    onValueChange = { hostPort = it },
                    label = { Text("Port") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = pin,
                    onValueChange = { pin = it },
                    label = { Text("6-digit PIN") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                OutlinedTextField(
                    value = deviceName,
                    onValueChange = { deviceName = it },
                    label = { Text("Phone name") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
            }

            if (errorMsg != null) {
                Text(errorMsg!!, color = OneColors.Danger, fontSize = 12.5.sp)
            }

            Button(
                onClick = {
                    pairing = true
                    errorMsg = null
                    scope.launch {
                        val res = client.pairAndConnect(hostIp, hostPort.toIntOrNull() ?: 7878, pin, deviceName)
                        pairing = false
                        res.onSuccess { pin = "" }
                        res.onFailure { errorMsg = it.message }
                    }
                },
                enabled = hostIp.isNotBlank() && pin.isNotBlank() && !pairing,
                modifier = Modifier.fillMaxWidth().height(48.dp),
                shape = CircleShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = OneColors.Accent,
                    contentColor = OneColors.TextOnAccent,
                    disabledContainerColor = OneColors.SurfaceHigh,
                    disabledContentColor = OneColors.TextMuted
                )
            ) {
                Text(if (pairing) "Pairing..." else "Pair & Connect", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
fun TouchpadScreen(client: OneControllClient) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val appPrefs = remember { context.getSharedPreferences("onecontroll_prefs", Context.MODE_PRIVATE) }
    val connected by client.connected.collectAsState()
    val volumeLevel by client.volumeLevel.collectAsState()
    val volumeMuted by client.volumeMuted.collectAsState()
    val audioSessions by client.audioSessions.collectAsState()
    var keyboardText by remember { mutableStateOf("") }
    var sliderPos by remember { mutableFloatStateOf(volumeLevel.toFloat()) }
    var masterDragging by remember { mutableStateOf(false) }
    var masterTouchMs by remember { mutableLongStateOf(0L) }
    var masterSentMs by remember { mutableLongStateOf(0L) }
    LaunchedEffect(volumeLevel) {
        val settled = System.currentTimeMillis() - masterTouchMs > 500L
        if (!masterDragging && settled) sliderPos = volumeLevel.toFloat()
    }

    // Precision DPI & behavior settings (live-synced with Settings screen)
    var selectedDpi by remember { mutableIntStateOf(appPrefs.getInt("trackpad_dpi", 1200)) }
    var useAccel by remember { mutableStateOf(appPrefs.getBoolean("trackpad_accel", true)) }
    var tapClick by remember { mutableStateOf(appPrefs.getBoolean("trackpad_tap_click", true)) }
    var naturalScroll by remember { mutableStateOf(appPrefs.getBoolean("trackpad_natural_scroll", false)) }
    var scrollSpeed by remember { mutableFloatStateOf(appPrefs.getFloat("trackpad_scroll_speed", 1.0f)) }
    val audioOutputName by client.audioOutputName.collectAsState()

    DisposableEffect(appPrefs) {
        val l = android.content.SharedPreferences.OnSharedPreferenceChangeListener { p, _ ->
            selectedDpi = p.getInt("trackpad_dpi", 1200)
            useAccel = p.getBoolean("trackpad_accel", true)
            tapClick = p.getBoolean("trackpad_tap_click", true)
            naturalScroll = p.getBoolean("trackpad_natural_scroll", false)
            scrollSpeed = p.getFloat("trackpad_scroll_speed", 1.0f)
        }
        appPrefs.registerOnSharedPreferenceChangeListener(l)
        onDispose { appPrefs.unregisterOnSharedPreferenceChangeListener(l) }
    }

    val activeDpiPreset = remember(selectedDpi) {
        TrackpadDpiPresets.find { it.dpi == selectedDpi } ?: TrackpadDpiPresets[2]
    }
    val dpiScaleState = rememberUpdatedState(activeDpiPreset.scale)
    val useAccelState = rememberUpdatedState(useAccel)
    val tapClickState = rememberUpdatedState(tapClick)
    val naturalScrollState = rememberUpdatedState(naturalScroll)
    val scrollSpeedState = rememberUpdatedState(scrollSpeed)
    val densityFactor = density.density.coerceAtLeast(1f)

    // Collapsible dropdown panels (collapsed by default for maximum trackpad area)
    var showKeyboardPanel by remember { mutableStateOf(false) }
    var showVolumePanel by remember { mutableStateOf(false) }
    // Resizable trackpad height: null = auto-fill remaining screen space; dragged = custom dp
    var customTrackpadHeightDp by remember { mutableStateOf<Float?>(null) }
    var measuredTrackpadHeightDp by remember { mutableFloatStateOf(360f) }

    val anyPanelOpen = showKeyboardPanel || showVolumePanel
    val scrollState = rememberScrollState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .then(if (anyPanelOpen || customTrackpadHeightDp != null) Modifier.verticalScroll(scrollState) else Modifier)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Resizable Precision Multi-Touch Trackpad (DPI-normalized + sub-pixel residual accumulator)
        val trackpadModifier = when {
            customTrackpadHeightDp != null -> Modifier.fillMaxWidth().height(customTrackpadHeightDp!!.dp)
            anyPanelOpen -> Modifier.fillMaxWidth().height(250.dp)
            else -> Modifier.fillMaxWidth().weight(1f)
        }

        Column(
            modifier = trackpadModifier
                .clip(RoundedCornerShape(18.dp))
                .background(OneColors.Surface)
                .border(1.dp, if (connected) OneColors.BorderStrong else OneColors.BorderSubtle, RoundedCornerShape(18.dp))
                .onSizeChanged { sz ->
                    if (sz.height > 0) {
                        measuredTrackpadHeightDp = with(density) { sz.height.toDp().value }
                    }
                }
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .pointerInput(connected, densityFactor) {
                        if (!connected) return@pointerInput
                        var lastTapMs = 0L
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val downTime = System.currentTimeMillis()
                            var totalMovedDp = 0f
                            var multiMovedDp = 0f
                            var prevX = down.position.x
                            var prevY = down.position.y
                            var remX = 0f
                            var remY = 0f
                            var smoothDx = 0f
                            var smoothDy = 0f
                            var lastSendMs = 0L
                            var scrollRem = 0f
                            var maxFingers = 1

                            while (true) {
                                val event = awaitPointerEvent()
                                val pressed = event.changes.filter { it.pressed }
                                if (pressed.isEmpty()) {
                                    // Flush any remaining whole pixels before tap/release check
                                    val flushX = remX.toInt()
                                    val flushY = remY.toInt()
                                    if (flushX != 0 || flushY != 0) {
                                        client.mouseMove(flushX, flushY)
                                    }
                                    val elapsed = System.currentTimeMillis() - downTime
                                    if (tapClickState.value) {
                                        when {
                                            maxFingers >= 3 && multiMovedDp < 10f && elapsed < 350L -> {
                                                client.mouseClick("middle", false)
                                                lastTapMs = 0L
                                            }
                                            maxFingers == 2 && multiMovedDp < 8f && elapsed < 320L -> {
                                                client.mouseClick("right", false)
                                                lastTapMs = 0L
                                            }
                                            maxFingers == 1 && totalMovedDp < 6.5f -> {
                                                if (elapsed > 420) {
                                                    client.mouseClick("right", false)
                                                } else if (System.currentTimeMillis() - lastTapMs < 280) {
                                                    client.mouseClick("left", true)
                                                    lastTapMs = 0L
                                                } else {
                                                    client.mouseClick("left", false)
                                                    lastTapMs = System.currentTimeMillis()
                                                }
                                            }
                                        }
                                    }
                                    break
                                }
                                if (pressed.size >= 2) {
                                    val firstMulti = maxFingers < 2
                                    if (pressed.size > maxFingers) maxFingers = pressed.size
                                    val avgY = pressed.map { it.position.y }.average().toFloat()
                                    if (firstMulti) {
                                        prevY = avgY
                                    } else {
                                        val dyDp = (avgY - prevY) / densityFactor
                                        prevY = avgY
                                        multiMovedDp += abs(dyDp)
                                        if (abs(dyDp) > 0.15f) {
                                            val dir = if (naturalScrollState.value) -1f else 1f
                                            scrollRem += dyDp * dir * 0.16f * scrollSpeedState.value
                                            val ticks = scrollRem.toInt()
                                            if (ticks != 0) {
                                                client.mouseScroll(0, ticks)
                                                scrollRem -= ticks
                                            }
                                        }
                                    }
                                    pressed.forEach { it.consume() }
                                } else {
                                    if (maxFingers > 1) {
                                        // Avoid jump when lifting second finger
                                        prevX = pressed.first().position.x
                                        prevY = pressed.first().position.y
                                        pressed.first().consume()
                                        continue
                                    }
                                    val p = pressed.first()
                                    val rawDxDp = (p.position.x - prevX) / densityFactor
                                    val rawDyDp = (p.position.y - prevY) / densityFactor
                                    prevX = p.position.x
                                    prevY = p.position.y
                                    val rawDistDp = kotlin.math.hypot(rawDxDp, rawDyDp)
                                    totalMovedDp += rawDistDp

                                    // Deadzone + adaptive exponential smoothing eliminate digitizer jitter
                                    if (rawDistDp > 0.18f) {
                                        val alpha = when {
                                            rawDistDp < 1.0f -> 0.38f
                                            rawDistDp < 4.0f -> 0.56f
                                            else -> 0.80f
                                        }
                                        smoothDx = smoothDx * (1f - alpha) + rawDxDp * alpha
                                        smoothDy = smoothDy * (1f - alpha) + rawDyDp * alpha
                                        val distDp = kotlin.math.hypot(smoothDx, smoothDy)

                                        val accelMult = if (!useAccelState.value) {
                                            1.0f
                                        } else when {
                                            distDp < 1.2f -> 0.85f
                                            distDp < 3.5f -> 1.05f + (distDp - 1.2f) * 0.12f
                                            distDp < 10.0f -> 1.33f + (distDp - 3.5f) * 0.09f
                                            else -> 1.95f.coerceAtMost(1.92f + (distDp - 10.0f) * 0.04f)
                                        }
                                        val scale = dpiScaleState.value * accelMult
                                        remX += smoothDx * scale
                                        remY += smoothDy * scale

                                        val nowMs = System.currentTimeMillis()
                                        val outX = remX.toInt()
                                        val outY = remY.toInt()
                                        if ((outX != 0 || outY != 0) && (nowMs - lastSendMs >= 8L || abs(outX) >= 2 || abs(outY) >= 2)) {
                                            client.mouseMove(outX, outY)
                                            remX -= outX
                                            remY -= outY
                                            lastSendMs = nowMs
                                        }
                                    } else {
                                        smoothDx *= 0.5f
                                        smoothDy *= 0.5f
                                    }
                                    p.consume()
                                }
                            }
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        if (connected) "Touchpad · ${activeDpiPreset.dpi} DPI" else "Not connected",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (connected) OneColors.TextSecondary else OneColors.TextMuted
                    )
                    Text(
                        if (connected) "Move · Tap click · 2-finger tap right · 3-finger middle" else "Tap Pair PC above to connect",
                        fontSize = 11.5.sp,
                        color = OneColors.TextMuted
                    )
                }
            }

            // Bottom Resize Drag Handle (drag vertically to resize, double-tap to auto-fit)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(22.dp)
                    .background(OneColors.SurfaceHigh.copy(alpha = 0.55f))
                    .pointerInput(Unit) {
                        detectTapGestures(onDoubleTap = { customTrackpadHeightDp = null })
                    }
                    .pointerInput(Unit) {
                        detectVerticalDragGestures { change, dragAmount ->
                            change.consume()
                            val deltaDp = with(density) { dragAmount.toDp().value }
                            val base = customTrackpadHeightDp ?: measuredTrackpadHeightDp
                            customTrackpadHeightDp = (base + deltaDp).coerceIn(180f, 560f)
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .width(42.dp)
                        .height(4.dp)
                        .clip(CircleShape)
                        .background(OneColors.BorderStrong)
                )
            }
        }

        // Tactile Mouse Click Bar (48dp touch targets)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            FilledTonalButton(
                onClick = { client.mouseClick("left", false) },
                enabled = connected,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.weight(2f).height(48.dp)
            ) { Text("Left Click", fontWeight = FontWeight.SemiBold) }
            OutlinedButton(
                onClick = { client.mouseClick("middle", false) },
                enabled = connected,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.weight(0.95f).height(48.dp),
                contentPadding = PaddingValues(0.dp)
            ) { Text("Mid", fontSize = 13.sp) }
            FilledTonalButton(
                onClick = { client.mouseClick("right", false) },
                enabled = connected,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.weight(1.3f).height(48.dp)
            ) { Text("Right", fontWeight = FontWeight.SemiBold) }
        }

        // Separate Dropdown Toggles for Keyboard and Volume & Media (48dp touch targets)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Surface(
                onClick = { showKeyboardPanel = !showKeyboardPanel },
                shape = RoundedCornerShape(12.dp),
                color = if (showKeyboardPanel) OneColors.AccentContainer else OneColors.Surface,
                border = BorderStroke(1.dp, if (showKeyboardPanel) OneColors.AccentBorder else OneColors.BorderSubtle),
                modifier = Modifier.weight(1f).height(48.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(
                            Icons.Outlined.Keyboard,
                            contentDescription = null,
                            tint = if (showKeyboardPanel) OneColors.Accent else OneColors.TextSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            "Keyboard",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = if (showKeyboardPanel) OneColors.Accent else OneColors.TextPrimary
                        )
                    }
                    Icon(
                        if (showKeyboardPanel) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown,
                        contentDescription = null,
                        tint = if (showKeyboardPanel) OneColors.Accent else OneColors.TextMuted,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Surface(
                onClick = {
                    val next = !showVolumePanel
                    showVolumePanel = next
                    if (next && connected) {
                        client.requestVolume()
                        client.requestAudioSessions()
                    }
                },
                shape = RoundedCornerShape(12.dp),
                color = if (showVolumePanel) OneColors.AccentContainer else OneColors.Surface,
                border = BorderStroke(1.dp, if (showVolumePanel) OneColors.AccentBorder else OneColors.BorderSubtle),
                modifier = Modifier.weight(1f).height(48.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(
                            if (volumeMuted || sliderPos <= 0f) Icons.AutoMirrored.Outlined.VolumeOff else Icons.AutoMirrored.Outlined.VolumeUp,
                            contentDescription = null,
                            tint = if (volumeMuted) OneColors.Danger else if (showVolumePanel) OneColors.Accent else OneColors.TextSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            "Volume · ${sliderPos.roundToInt()}%",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = if (showVolumePanel) OneColors.Accent else OneColors.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Icon(
                        if (showVolumePanel) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown,
                        contentDescription = null,
                        tint = if (showVolumePanel) OneColors.Accent else OneColors.TextMuted,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }

        // Dropdown 1: Keyboard Input & Everyday Keys + More Shortcuts
        AnimatedVisibility(visible = showKeyboardPanel) {
            TonalCard {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = keyboardText,
                        onValueChange = { keyboardText = it },
                        placeholder = { Text("Type text to PC...", fontSize = 13.5.sp) },
                        singleLine = true,
                        shape = RoundedCornerShape(10.dp),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = {
                            if (keyboardText.isNotEmpty()) {
                                client.sendText(keyboardText)
                                keyboardText = ""
                            }
                        }),
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = {
                            client.sendText(keyboardText)
                            keyboardText = ""
                        },
                        enabled = connected && keyboardText.isNotEmpty(),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.height(52.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = OneColors.Accent, contentColor = OneColors.TextOnAccent)
                    ) { Text("Send", fontWeight = FontWeight.SemiBold) }
                }

                KeyboardShortcutsDropdown(client = client, connected = connected)
            }
        }

        // Dropdown 2: Volume Slider, Media Transport & Clipboard Sync
        AnimatedVisibility(visible = showVolumePanel) {
            TonalCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = { client.pressKey("media_prev") },
                            enabled = connected,
                            modifier = Modifier.size(44.dp)
                        ) {
                            Icon(Icons.Outlined.SkipPrevious, contentDescription = "Previous", tint = OneColors.TextPrimary)
                        }
                        FilledTonalIconButton(
                            onClick = { client.pressKey("media_play_pause") },
                            enabled = connected,
                            modifier = Modifier.size(46.dp),
                            colors = IconButtonDefaults.filledTonalIconButtonColors(
                                containerColor = OneColors.AccentContainer,
                                contentColor = OneColors.Accent
                            )
                        ) {
                            Icon(Icons.Outlined.PlayArrow, contentDescription = "Play / Pause")
                        }
                        IconButton(
                            onClick = { client.pressKey("media_next") },
                            enabled = connected,
                            modifier = Modifier.size(44.dp)
                        ) {
                            Icon(Icons.Outlined.SkipNext, contentDescription = "Next", tint = OneColors.TextPrimary)
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = { client.switchAudioOutput() },
                            enabled = connected,
                            modifier = Modifier.size(44.dp)
                        ) {
                            Icon(Icons.Outlined.Headphones, contentDescription = "Switch Audio Output", tint = OneColors.Accent, modifier = Modifier.size(20.dp))
                        }
                        IconButton(
                            onClick = { client.requestClipboard() },
                            enabled = connected,
                            modifier = Modifier.size(44.dp)
                        ) {
                            Icon(Icons.Outlined.ContentPaste, contentDescription = "Pull PC Clipboard", tint = OneColors.TextSecondary, modifier = Modifier.size(20.dp))
                        }
                        IconButton(
                            onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                val text = cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                                if (text.isNotEmpty()) client.pushClipboard(text)
                            },
                            enabled = connected,
                            modifier = Modifier.size(44.dp)
                        ) {
                            Icon(Icons.Outlined.ContentCopy, contentDescription = "Push Phone Clipboard", tint = OneColors.TextSecondary, modifier = Modifier.size(20.dp))
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    IconButton(
                        onClick = { client.pressKey("volume_mute") },
                        enabled = connected,
                        modifier = Modifier.size(44.dp)
                    ) {
                        Icon(
                            if (volumeMuted || sliderPos <= 0f) Icons.AutoMirrored.Outlined.VolumeOff else Icons.AutoMirrored.Outlined.VolumeUp,
                            contentDescription = "Mute",
                            tint = if (volumeMuted) OneColors.Danger else OneColors.Accent,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    Slider(
                        value = sliderPos,
                        onValueChange = { v ->
                            masterDragging = true
                            masterTouchMs = System.currentTimeMillis()
                            sliderPos = v
                            if (masterTouchMs - masterSentMs >= 55L) {
                                masterSentMs = masterTouchMs
                                client.setVolume(v.roundToInt())
                            }
                        },
                        onValueChangeFinished = {
                            masterDragging = false
                            masterTouchMs = System.currentTimeMillis()
                            client.setVolume(sliderPos.roundToInt())
                        },
                        valueRange = 0f..100f,
                        enabled = connected,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = "${sliderPos.roundToInt()}%",
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        color = OneColors.TextSecondary,
                        modifier = Modifier.width(36.dp)
                    )
                }

                HorizontalDivider(color = OneColors.BorderSubtle)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Outlined.Tune, contentDescription = null, tint = OneColors.Accent, modifier = Modifier.size(16.dp))
                        Text(
                            text = if (audioSessions.isNotEmpty()) "Per-App Audio (${audioSessions.size})" else "Per-App Audio",
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = OneColors.TextPrimary
                        )
                        if (audioOutputName.isNotBlank()) {
                            Surface(
                                onClick = { if (connected) client.switchAudioOutput() },
                                shape = CircleShape,
                                color = OneColors.Canvas,
                                border = BorderStroke(1.dp, OneColors.BorderSubtle)
                            ) {
                                Text(
                                    text = audioOutputName,
                                    fontSize = 10.5.sp,
                                    color = OneColors.TextSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                    IconButton(
                        onClick = { if (connected) client.requestAudioSessions() },
                        enabled = connected,
                        modifier = Modifier.size(30.dp)
                    ) {
                        Icon(Icons.Outlined.Refresh, contentDescription = "Refresh Apps", tint = OneColors.TextSecondary, modifier = Modifier.size(16.dp))
                    }
                }

                if (audioSessions.isEmpty()) {
                    Text(
                        text = if (connected) "No active app audio streams on PC." else "Connect to PC to adjust app volumes.",
                        fontSize = 11.5.sp,
                        color = OneColors.TextMuted
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 180.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        audioSessions.forEach { app ->
                            key(app.pid, app.name) {
                                var localVol by remember { mutableFloatStateOf(app.volume.toFloat()) }
                                var isDragging by remember { mutableStateOf(false) }
                                var lastTouchMs by remember { mutableLongStateOf(0L) }
                                var lastSentMs by remember { mutableLongStateOf(0L) }
                                LaunchedEffect(app.volume) {
                                    val settled = System.currentTimeMillis() - lastTouchMs > 500L
                                    if (!isDragging && settled) localVol = app.volume.toFloat()
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    IconButton(
                                        onClick = { client.setAppMute(app.pid, !app.muted) },
                                        enabled = connected,
                                        modifier = Modifier.size(32.dp)
                                    ) {
                                        Icon(
                                            if (app.muted) Icons.AutoMirrored.Outlined.VolumeOff else Icons.AutoMirrored.Outlined.VolumeUp,
                                            contentDescription = "Mute ${app.name}",
                                            tint = if (app.muted) OneColors.Danger else OneColors.Accent,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                    Text(
                                        text = app.name,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = OneColors.TextPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.width(86.dp)
                                    )
                                    Slider(
                                        value = localVol,
                                        onValueChange = { v ->
                                            isDragging = true
                                            lastTouchMs = System.currentTimeMillis()
                                            localVol = v
                                            if (lastTouchMs - lastSentMs >= 55L) {
                                                lastSentMs = lastTouchMs
                                                client.setAppVolume(app.pid, v.roundToInt())
                                            }
                                        },
                                        onValueChangeFinished = {
                                            isDragging = false
                                            lastTouchMs = System.currentTimeMillis()
                                            client.setAppVolume(app.pid, localVol.roundToInt())
                                        },
                                        valueRange = 0f..100f,
                                        enabled = connected,
                                        modifier = Modifier.weight(1f).height(28.dp)
                                    )
                                    Text(
                                        text = "${localVol.roundToInt()}%",
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = OneColors.TextSecondary,
                                        modifier = Modifier.width(34.dp)
                                    )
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
fun KeyboardShortcutsDropdown(client: OneControllClient, connected: Boolean) {
    var expanded by remember { mutableStateOf(false) }

    val primaryKeys = remember {
        listOf(
            "Enter" to "enter",
            "Bksp" to "backspace",
            "Tab" to "tab",
            "Esc" to "escape",
            "Start" to "win",
        )
    }

    val everydayKeys = remember {
        listOf(
            "Space" to "space",
            "Copy" to "ctrl+c",
            "Paste" to "ctrl+v",
            "Undo" to "ctrl+z",
            "Alt+Tab" to "alt+tab",
        )
    }

    val moreShortcuts = remember {
        listOf(
            "Delete" to "delete",
            "Cut (Ctrl+X)" to "ctrl+x",
            "Redo (Ctrl+Y)" to "ctrl+y",
            "Select All (Ctrl+A)" to "ctrl+a",
            "Save (Ctrl+S)" to "ctrl+s",
            "Find (Ctrl+F)" to "ctrl+f",
            "Show Desktop (Win+D)" to "win+d",
            "Close Window (Alt+F4)" to "alt+f4",
            "Task Manager (Ctrl+Shift+Esc)" to "ctrl+shift+esc",
            "File Explorer (Win+E)" to "win+e",
            "Lock PC (Win+L)" to "win+l",
            "Fullscreen (F11)" to "f11",
            "Refresh (F5)" to "f5",
            "New Tab (Ctrl+T)" to "ctrl+t",
            "Close Tab (Ctrl+W)" to "ctrl+w",
            "Reopen Tab (Ctrl+Shift+T)" to "ctrl+shift+t",
            "Media Play / Pause" to "media_play_pause",
            "Next Track" to "media_next",
            "Previous Track" to "media_prev",
            "Volume Up" to "volume_up",
            "Volume Down" to "volume_down",
            "Mute Audio" to "volume_mute",
            "Arrow Up" to "up",
            "Arrow Down" to "down",
            "Arrow Left" to "left",
            "Arrow Right" to "right",
            "Home" to "home",
            "End" to "end",
            "Page Up" to "pageup",
            "Page Down" to "pagedown",
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
        // Row 1: Core everyday keys (48dp touch targets)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
            primaryKeys.forEachIndexed { idx, (label, keyCode) ->
                QuickKeyChip(
                    label = label,
                    enabled = connected,
                    accent = idx == 0, // Highlight Enter as primary action key
                    modifier = Modifier.weight(1f),
                    onClick = { client.pressKey(keyCode) }
                )
            }
        }

        // Row 2: Frequent navigation & editing actions (48dp touch targets)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
            everydayKeys.forEach { (label, keyCode) ->
                QuickKeyChip(
                    label = label,
                    enabled = connected,
                    modifier = Modifier.weight(1f),
                    onClick = { client.pressKey(keyCode) }
                )
            }
        }

        // More Shortcuts dropdown for power / system / navigation keys
        Box(modifier = Modifier.fillMaxWidth()) {
            OutlinedButton(
                onClick = { expanded = true },
                enabled = connected,
                modifier = Modifier.fillMaxWidth().height(48.dp),
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, OneColors.BorderStrong)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("More Shortcuts", fontSize = 13.sp, color = OneColors.TextSecondary)
                    Icon(Icons.Outlined.ArrowDropDown, contentDescription = "Open more shortcuts", tint = OneColors.Accent)
                }
            }

            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
                modifier = Modifier
                    .fillMaxWidth(0.88f)
                    .heightIn(max = 340.dp)
                    .background(OneColors.SurfaceHigh)
            ) {
                moreShortcuts.forEach { (label, keyCode) ->
                    DropdownMenuItem(
                        text = { Text(label, color = OneColors.TextPrimary, fontSize = 13.5.sp) },
                        onClick = {
                            client.pressKey(keyCode)
                            expanded = false
                        }
                    )
                }
            }
        }
    }
}

@Composable
fun QuickKeyChip(
    label: String,
    enabled: Boolean,
    accent: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(10.dp),
        color = if (accent) OneColors.AccentContainer else OneColors.Canvas,
        border = BorderStroke(1.dp, if (accent) OneColors.AccentBorder else OneColors.BorderSubtle),
        modifier = modifier.height(48.dp)
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 4.dp)) {
            Text(
                text = label,
                fontSize = 12.sp,
                fontWeight = if (accent) FontWeight.SemiBold else FontWeight.Medium,
                color = if (accent) OneColors.Accent else OneColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
fun TonalCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = OneColors.Surface,
        border = BorderStroke(1.dp, OneColors.BorderSubtle),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            content = content
        )
    }
}
