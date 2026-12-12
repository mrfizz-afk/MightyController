package dev.onecontroll.phone.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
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
    Files("Files"),
    Commands("Commands"),
    Connect("Connect"),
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
    var activeTab by remember { mutableStateOf(if (connected) PhoneTab.Touchpad else PhoneTab.Connect) }
    var statsFullscreen by remember { mutableStateOf(false) }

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

    LaunchedEffect(Unit) {
        client.clipboardFromPc.collect { clipText ->
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("OneControll", clipText))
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
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(
                            modifier = Modifier
                                .size(24.dp)
                                .clip(RoundedCornerShape(7.dp))
                                .background(OneColors.AccentContainer)
                                .border(1.dp, OneColors.AccentBorder, RoundedCornerShape(7.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(9.dp)
                                    .clip(CircleShape)
                                    .background(OneColors.Accent)
                            )
                        }
                        Text(
                            text = if (activeTab == PhoneTab.Connect) "Connect" else "OneControll",
                            fontWeight = FontWeight.Bold,
                            fontSize = 17.sp,
                        )
                    }
                },
                actions = {
                    IconButton(onClick = {
                        activeTab = PhoneTab.Commands
                        if (connected) client.requestCommands()
                    }) {
                        Icon(
                            Icons.Outlined.Terminal,
                            contentDescription = "Commands",
                            tint = if (activeTab == PhoneTab.Commands) OneColors.Accent else OneColors.TextSecondary
                        )
                    }
                    Surface(
                        onClick = {
                            activeTab = if (activeTab == PhoneTab.Connect && connected) PhoneTab.Touchpad else PhoneTab.Connect
                        },
                        shape = CircleShape,
                        color = if (connected) OneColors.SuccessBg else OneColors.SurfaceHigh,
                        border = BorderStroke(1.dp, if (connected) ColorSuccessBorder else OneColors.BorderStrong),
                        modifier = Modifier.padding(end = 12.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(7.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(if (connected) OneColors.Success else OneColors.Warning)
                            )
                            Text(
                                text = if (connected) pcName.ifBlank { "Connected" } else "Pair PC",
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (connected) ColorSuccessText else OneColors.TextPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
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
                    Triple(PhoneTab.Files, "Files", Icons.Outlined.Folder),
                )
                navItems.forEach { (tab, label, icon) ->
                    NavigationBarItem(
                        selected = activeTab == tab,
                        onClick = {
                            activeTab = tab
                            if (tab == PhoneTab.Files && connected) {
                                scope.launch { client.refreshFiles() }
                            } else if (tab == PhoneTab.Commands && connected) {
                                client.requestCommands()
                            }
                        },
                        icon = { Icon(icon, contentDescription = label) },
                        label = { Text(label, fontSize = 11.sp, maxLines = 1) },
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
                PhoneTab.Screen -> ScreenScreen(client)
                PhoneTab.Media -> MediaScreen(client, micStreamer)
                PhoneTab.Stats -> StatsScreen(client, fullscreen = false, onToggleFullscreen = { statsFullscreen = it })
                PhoneTab.Files -> FilesScreen(client)
                PhoneTab.Commands -> CommandsScreen(client)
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

        // Saved PCs Card
        if (savedPcs.isNotEmpty()) {
            TonalCard {
                Text("Saved PCs", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                savedPcs.forEach { pc ->
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = OneColors.Canvas,
                        border = BorderStroke(1.dp, OneColors.BorderSubtle),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(pc.pcName, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                                Text("${pc.ip}:${pc.port}", fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = OneColors.TextMuted)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Button(
                                    onClick = { client.connect(pc.ip, pc.port, pc.token, pc.pcName) },
                                    modifier = Modifier.height(40.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = OneColors.Accent, contentColor = OneColors.TextOnAccent)
                                ) {
                                    Text("Connect", fontWeight = FontWeight.SemiBold)
                                }
                                IconButton(onClick = { client.removeSavedPc(pc.token) }) {
                                    Icon(Icons.Outlined.Delete, contentDescription = "Forget", tint = OneColors.TextMuted)
                                }
                            }
                        }
                    }
                }
            }
        }

        // Pair with 6-digit PIN Card
        TonalCard {
            Text("Pair with 6-digit PIN", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
            Text("Enter the IP and PIN shown on OneControll PC.", fontSize = 12.5.sp, color = OneColors.TextSecondary)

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
    val connected by client.connected.collectAsState()
    var keyboardText by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Ultra-low-latency multi-touch gesture trackpad (1-finger move/tap, 2-finger scroll)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(16.dp))
                .background(OneColors.Surface)
                .border(1.dp, OneColors.BorderSubtle, RoundedCornerShape(16.dp))
                .pointerInput(connected) {
                    if (!connected) return@pointerInput
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        var totalMoved = 0f
                        var prevX = down.position.x
                        var prevY = down.position.y
                        var wasTwoFinger = false

                        while (true) {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.filter { it.pressed }
                            if (pressed.isEmpty()) {
                                if (!wasTwoFinger && totalMoved < 14f) {
                                    client.mouseClick("left", false)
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
                                if (abs(dx) >= 0.8f || abs(dy) >= 0.8f) {
                                    client.mouseMove((dx * 1.65f).roundToInt(), (dy * 1.65f).roundToInt())
                                }
                                p.consume()
                            }
                        }
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    if (connected) "Touchpad" else "Not connected",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = OneColors.TextMuted
                )
                Text(
                    if (connected) "1-finger move/tap · 2-finger scroll" else "Tap Pair PC above to connect",
                    fontSize = 12.sp,
                    color = OneColors.TextMuted
                )
            }
        }

        // Thumb mouse buttons
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            FilledTonalButton(
                onClick = { client.mouseClick("left", false) },
                enabled = connected,
                modifier = Modifier.weight(2f).height(48.dp)
            ) { Text("Left Click") }
            OutlinedButton(
                onClick = { client.mouseClick("middle", false) },
                enabled = connected,
                modifier = Modifier.weight(1f).height(48.dp)
            ) { Text("Mid") }
            FilledTonalButton(
                onClick = { client.mouseClick("right", false) },
                enabled = connected,
                modifier = Modifier.weight(1.3f).height(48.dp)
            ) { Text("Right") }
        }

        // Keyboard & Media card
        TonalCard {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = keyboardText,
                    onValueChange = { keyboardText = it },
                    placeholder = { Text("Type text to PC...") },
                    singleLine = true,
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
                    modifier = Modifier.height(52.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = OneColors.Accent, contentColor = OneColors.TextOnAccent)
                ) { Text("Send") }
            }

            // Clean Keyboard Shortcuts Dropdown below Type text (replaces cluttered multi-row chips)
            KeyboardShortcutsDropdown(client = client, connected = connected)

            // Compact 1-row essentials + clipboard
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                QuickKeyChip("Enter", connected, Modifier.weight(1f)) { client.pressKey("enter") }
                QuickKeyChip("Back", connected, Modifier.weight(1f)) { client.pressKey("backspace") }
                QuickKeyChip("Play/Pause", connected, Modifier.weight(1.3f)) { client.pressKey("media_play_pause") }
                QuickKeyChip("Pull Clip", connected, Modifier.weight(1.1f)) { client.requestClipboard() }
                QuickKeyChip("Push Clip", connected, Modifier.weight(1.1f)) {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val text = cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                    if (text.isNotEmpty()) client.pushClipboard(text)
                }
            }
        }
    }
}

@Composable
fun KeyboardShortcutsDropdown(client: OneControllClient, connected: Boolean) {
    var expanded by remember { mutableStateOf(false) }

    val shortcuts = remember {
        listOf(
            "Enter" to "enter",
            "Backspace" to "backspace",
            "Escape (Esc)" to "escape",
            "Tab" to "tab",
            "Delete" to "delete",
            "Space" to "space",
            "Windows Key" to "win",
            "Copy (Ctrl+C)" to "ctrl+c",
            "Paste (Ctrl+V)" to "ctrl+v",
            "Cut (Ctrl+X)" to "ctrl+x",
            "Undo (Ctrl+Z)" to "ctrl+z",
            "Redo (Ctrl+Y)" to "ctrl+y",
            "Select All (Ctrl+A)" to "ctrl+a",
            "Save (Ctrl+S)" to "ctrl+s",
            "Find (Ctrl+F)" to "ctrl+f",
            "Switch App (Alt+Tab)" to "alt+tab",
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

    Box(modifier = Modifier.fillMaxWidth()) {
        OutlinedButton(
            onClick = { expanded = true },
            enabled = connected,
            modifier = Modifier.fillMaxWidth().height(44.dp),
            shape = RoundedCornerShape(10.dp),
            border = BorderStroke(1.dp, OneColors.BorderStrong)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Keyboard Shortcuts (40+ keys)", fontSize = 13.sp, color = OneColors.TextPrimary)
                Icon(Icons.Outlined.ArrowDropDown, contentDescription = "Open shortcuts", tint = OneColors.Accent)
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
            shortcuts.forEach { (label, keyCode) ->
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

@Composable
fun QuickKeyChip(label: String, enabled: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(8.dp),
        color = OneColors.Canvas,
        border = BorderStroke(1.dp, OneColors.BorderSubtle),
        modifier = modifier.height(40.dp)
    ) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 6.dp)) {
            Text(label, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = OneColors.TextPrimary, maxLines = 1)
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
