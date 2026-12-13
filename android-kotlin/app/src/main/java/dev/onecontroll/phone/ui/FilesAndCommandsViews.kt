package dev.onecontroll.phone.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.DriveFileMove
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.onecontroll.phone.net.OneControllClient
import dev.onecontroll.phone.net.PcDrive
import dev.onecontroll.phone.net.PcFsEntry
import dev.onecontroll.phone.net.PcShortcut
import dev.onecontroll.phone.net.RemoteCommand
import dev.onecontroll.phone.net.formatBytes
import dev.onecontroll.phone.theme.OneColors
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun FilesScreen(client: OneControllClient) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val connected by client.connected.collectAsState()
    val transfer by client.transfer.collectAsState()

    var drives by remember { mutableStateOf<List<PcDrive>>(emptyList()) }
    var shortcuts by remember { mutableStateOf<List<PcShortcut>>(emptyList()) }
    var currentPath by remember { mutableStateOf<String?>(null) }
    var parentPath by remember { mutableStateOf<String?>(null) }
    var entries by remember { mutableStateOf<List<PcFsEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var statusBanner by remember { mutableStateOf<String?>(null) }

    // Filter & sort state
    var searchQuery by remember { mutableStateOf("") }
    var kindFilter by remember { mutableStateOf("all") }
    var sortBy by remember { mutableStateOf("name") }
    var sortDesc by remember { mutableStateOf(false) }

    // Clipboard for Copy / Move (Cut) + Multi-select
    var clipboardPaths by remember { mutableStateOf<List<String>>(emptyList()) }
    var clipboardMode by remember { mutableStateOf<String?>(null) } // "copy" | "move"
    var selectedPaths by remember { mutableStateOf<Set<String>>(emptySet()) }

    // Dialogs & menus
    var menuEntry by remember { mutableStateOf<PcFsEntry?>(null) }
    var showNewFolderDialog by remember { mutableStateOf(false) }
    var newFolderName by remember { mutableStateOf("") }
    var renameTarget by remember { mutableStateOf<PcFsEntry?>(null) }
    var renameText by remember { mutableStateOf("") }
    var deleteTargets by remember { mutableStateOf<List<String>>(emptyList()) }

    val dateFmt = remember { SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()) }

    fun showNotice(msg: String) {
        statusBanner = msg
    }

    LaunchedEffect(statusBanner) {
        if (statusBanner != null) {
            kotlinx.coroutines.delay(2400)
            statusBanner = null
        }
    }

    fun loadDrives() {
        if (!connected) return
        scope.launch {
            loading = true
            val (d, s) = client.fetchPcDrives()
            drives = d
            shortcuts = s
            loading = false
        }
    }

    fun loadDir(path: String, q: String = searchQuery, k: String = kindFilter, s: String = sortBy, d: Boolean = sortDesc) {
        if (!connected) return
        scope.launch {
            loading = true
            val res = client.listPcDir(path, q, k, s, d)
            if (res != null) {
                currentPath = res.first
                parentPath = res.second
                entries = res.third
                selectedPaths = emptySet()
            } else {
                showNotice("Could not open folder")
            }
            loading = false
        }
    }

    LaunchedEffect(connected) {
        if (connected) {
            if (currentPath == null) loadDrives() else loadDir(currentPath!!)
        }
    }

    LaunchedEffect(searchQuery, kindFilter, sortBy, sortDesc) {
        val path = currentPath
        if (connected && path != null) {
            loadDir(path, searchQuery, kindFilter, sortBy, sortDesc)
        }
    }

    // Native Android multi-file picker -> uploads to currently open PC folder (or Shared folder if at Drives root)
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            scope.launch {
                val targetDir = currentPath
                for (uri in uris) {
                    if (targetDir != null) {
                        client.fsUploadUriToDir(uri, targetDir)
                    } else {
                        client.uploadUri(uri)
                    }
                }
                if (targetDir != null) loadDir(targetDir)
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text("PC File Explorer", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                Text(
                    if (!connected) "Connect to PC to browse all drives"
                    else currentPath ?: "${drives.size} drives · tap any drive or shortcut",
                    fontSize = 12.sp,
                    color = OneColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilledTonalIconButton(
                    onClick = { filePicker.launch(arrayOf("*/*")) },
                    enabled = connected && transfer == null,
                    modifier = Modifier.size(40.dp)
                ) {
                    Icon(Icons.Outlined.UploadFile, contentDescription = "Upload files", tint = OneColors.Accent, modifier = Modifier.size(20.dp))
                }
                FilledTonalIconButton(
                    onClick = { if (currentPath == null) loadDrives() else loadDir(currentPath!!) },
                    enabled = connected,
                    modifier = Modifier.size(40.dp)
                ) {
                    Icon(Icons.Outlined.Refresh, contentDescription = "Refresh", tint = OneColors.Accent, modifier = Modifier.size(20.dp))
                }
            }
        }

        // Allow PC to browse all phone storage (Android 11+) — auto-refresh on resume
        var hasAllFiles by remember { mutableStateOf(client.hasAllFilesAccess()) }
        val lifecycleOwner = LocalLifecycleOwner.current
        DisposableEffect(lifecycleOwner) {
            val obs = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    val nowHas = client.hasAllFilesAccess()
                    if (nowHas && !hasAllFiles) {
                        client.refreshLastPhoneFs()
                    }
                    hasAllFiles = nowHas
                }
            }
            lifecycleOwner.lifecycle.addObserver(obs)
            onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !hasAllFiles) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = OneColors.SurfaceHigh,
                border = BorderStroke(1.dp, OneColors.BorderSubtle),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("PC Phone Explorer", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                        Text("Allow All Files Access so your PC can browse & manage phone storage", fontSize = 11.sp, color = OneColors.TextSecondary)
                    }
                    Spacer(Modifier.width(8.dp))
                    FilledTonalButton(
                        onClick = {
                            runCatching {
                                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                                    data = Uri.parse("package:${context.packageName}")
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                context.startActivity(intent)
                            }.onFailure {
                                val fallback = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                context.startActivity(fallback)
                            }
                            hasAllFiles = client.hasAllFilesAccess()
                        },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text("Allow", fontSize = 12.sp)
                    }
                }
            }
        }

        // Status banner
        if (statusBanner != null) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = OneColors.AccentContainer,
                border = BorderStroke(1.dp, OneColors.AccentBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    statusBanner!!,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = OneColors.Accent,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                )
            }
        }

        // Live transfer progress bar
        transfer?.let { t ->
            TonalCard {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("${t.direction}: ${t.filename}", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Text("${(t.progress * 100).toInt()}%", fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = OneColors.Accent)
                }
                LinearProgressIndicator(
                    progress = { t.progress },
                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape),
                    color = OneColors.Accent,
                    trackColor = OneColors.Canvas
                )
            }
        }

        // Copy / Move (Paste Here) bar
        if (clipboardPaths.isNotEmpty() && clipboardMode != null) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = OneColors.Surface,
                border = BorderStroke(1.dp, OneColors.AccentBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        "${if (clipboardMode == "move") "Moving" else "Copying"} ${clipboardPaths.size} item(s)",
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = OneColors.Accent,
                        modifier = Modifier.weight(1f)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Button(
                            onClick = {
                                val dest = currentPath ?: return@Button
                                scope.launch {
                                    val err = if (clipboardMode == "move") {
                                        client.fsMove(clipboardPaths, dest)
                                    } else {
                                        client.fsCopy(clipboardPaths, dest)
                                    }
                                    if (err == null) {
                                        showNotice(if (clipboardMode == "move") "Moved here" else "Copied here")
                                        clipboardPaths = emptyList()
                                        clipboardMode = null
                                        loadDir(dest)
                                    } else {
                                        showNotice("Paste failed: $err")
                                    }
                                }
                            },
                            enabled = currentPath != null && connected,
                            modifier = Modifier.height(34.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = OneColors.Accent, contentColor = OneColors.TextOnAccent)
                        ) { Text("Paste Here", fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }
                        IconButton(
                            onClick = { clipboardPaths = emptyList(); clipboardMode = null },
                            modifier = Modifier.size(34.dp)
                        ) {
                            Icon(Icons.Outlined.Close, contentDescription = "Cancel", tint = OneColors.TextMuted, modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }
        }

        // Multi-select batch action bar
        if (selectedPaths.isNotEmpty() && currentPath != null) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = OneColors.Surface,
                border = BorderStroke(1.dp, OneColors.BorderSubtle),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("${selectedPaths.size} selected", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = {
                            clipboardPaths = selectedPaths.toList()
                            clipboardMode = "copy"
                            selectedPaths = emptySet()
                        }) { Text("Copy", fontSize = 12.sp, color = OneColors.Accent) }
                        TextButton(onClick = {
                            clipboardPaths = selectedPaths.toList()
                            clipboardMode = "move"
                            selectedPaths = emptySet()
                        }) { Text("Move", fontSize = 12.sp, color = OneColors.Accent) }
                        TextButton(onClick = {
                            deleteTargets = selectedPaths.toList()
                        }) { Text("Delete", fontSize = 12.sp, color = OneColors.Danger) }
                        IconButton(onClick = { selectedPaths = emptySet() }, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Outlined.Close, contentDescription = "Clear selection", tint = OneColors.TextMuted, modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }
        }

        if (currentPath == null) {
            // ======================== DRIVES & SHORTCUTS VIEW ========================
            if (shortcuts.isNotEmpty()) {
                TonalCard {
                    Text("Quick Access", fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.horizontalScroll(rememberScrollState())
                    ) {
                        shortcuts.forEach { sc ->
                            AssistChip(
                                onClick = {
                                    searchQuery = ""
                                    kindFilter = "all"
                                    loadDir(sc.path, "", "all", sortBy, sortDesc)
                                },
                                leadingIcon = {
                                    Icon(Icons.Outlined.Folder, contentDescription = null, tint = OneColors.Accent, modifier = Modifier.size(16.dp))
                                },
                                label = { Text(sc.name, fontSize = 12.sp) }
                            )
                        }
                    }
                }
            }

            TonalCard {
                Text("PC Drives (${drives.size})", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                if (loading && drives.isEmpty()) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = OneColors.Accent)
                } else if (drives.isEmpty()) {
                    Text(
                        if (connected) "No drives reported yet. Tap Refresh." else "Connect to your PC to browse drives.",
                        fontSize = 12.5.sp,
                        color = OneColors.TextMuted
                    )
                } else {
                    drives.forEachIndexed { idx, d ->
                        if (idx > 0) HorizontalDivider(color = OneColors.BorderSubtle)
                        val usedBytes = (d.totalBytes - d.freeBytes).coerceAtLeast(0L)
                        val usedPct = if (d.totalBytes > 0) (usedBytes.toFloat() / d.totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
                        Column(
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    searchQuery = ""
                                    kindFilter = "all"
                                    loadDir(d.mount, "", "all", sortBy, sortDesc)
                                }
                                .padding(vertical = 6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Icon(Icons.Outlined.Storage, contentDescription = null, tint = OneColors.Accent, modifier = Modifier.size(20.dp))
                                    Text(
                                        if (d.label.isNotBlank()) "${d.mount} (${d.label})" else d.mount,
                                        fontSize = 14.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = OneColors.TextPrimary
                                    )
                                }
                                Text(d.fsType, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = OneColors.TextMuted)
                            }
                            LinearProgressIndicator(
                                progress = { usedPct },
                                modifier = Modifier.fillMaxWidth().height(6.dp).clip(CircleShape),
                                color = if (usedPct > 0.9f) OneColors.Danger else OneColors.Accent,
                                trackColor = OneColors.Canvas
                            )
                            Text(
                                "${formatBytes(d.freeBytes)} free of ${formatBytes(d.totalBytes)}",
                                fontSize = 11.5.sp,
                                fontFamily = FontFamily.Monospace,
                                color = OneColors.TextSecondary
                            )
                        }
                    }
                }
            }
        } else {
            // ======================== FOLDER BROWSER VIEW ========================
            TonalCard {
                // Navigation + New Folder + Upload Here
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        onClick = {
                            if (parentPath != null) {
                                searchQuery = ""
                                loadDir(parentPath!!, "", kindFilter, sortBy, sortDesc)
                            } else {
                                currentPath = null
                                entries = emptyList()
                                selectedPaths = emptySet()
                                loadDrives()
                            }
                        },
                        modifier = Modifier.height(36.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp)
                    ) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Up", modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (parentPath != null) "Up" else "Drives", fontSize = 12.sp)
                    }
                    OutlinedButton(
                        onClick = {
                            currentPath = null
                            entries = emptyList()
                            selectedPaths = emptySet()
                            loadDrives()
                        },
                        modifier = Modifier.height(36.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp)
                    ) {
                        Icon(Icons.Outlined.Storage, contentDescription = "All Drives", modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Drives", fontSize = 12.sp)
                    }
                    Spacer(Modifier.weight(1f))
                    FilledTonalIconButton(
                        onClick = {
                            newFolderName = ""
                            showNewFolderDialog = true
                        },
                        enabled = connected,
                        modifier = Modifier.size(36.dp)
                    ) {
                        Icon(Icons.Outlined.CreateNewFolder, contentDescription = "New folder", tint = OneColors.Accent, modifier = Modifier.size(18.dp))
                    }
                }

                // Search filter
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("Filter files in this folder...", fontSize = 12.5.sp) },
                    leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(Icons.Outlined.Close, contentDescription = "Clear", modifier = Modifier.size(16.dp))
                            }
                        }
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                // Type filter chips
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.horizontalScroll(rememberScrollState())
                ) {
                    listOf(
                        "all" to "All",
                        "folder" to "Folders",
                        "image" to "Images",
                        "video" to "Videos",
                        "doc" to "Docs",
                        "code" to "Code",
                        "archive" to "Archives",
                    ).forEach { (id, label) ->
                        FilterChip(
                            selected = kindFilter == id,
                            onClick = { kindFilter = id },
                            label = { Text(label, fontSize = 11.5.sp) }
                        )
                    }
                }

                // Sort row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("${entries.size} items", fontSize = 11.5.sp, fontFamily = FontFamily.Monospace, color = OneColors.TextMuted)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        listOf("name" to "Name", "date" to "Date", "size" to "Size").forEach { (id, label) ->
                            FilterChip(
                                selected = sortBy == id,
                                onClick = {
                                    if (sortBy == id) sortDesc = !sortDesc else {
                                        sortBy = id
                                        sortDesc = id != "name"
                                    }
                                },
                                label = {
                                    Text(
                                        if (sortBy == id) "$label ${if (sortDesc) "↓" else "↑"}" else label,
                                        fontSize = 11.sp
                                    )
                                }
                            )
                        }
                    }
                }

                if (loading) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = OneColors.Accent)
                }

                if (entries.isEmpty() && !loading) {
                    Text(
                        if (searchQuery.isNotBlank() || kindFilter != "all") "No matching files in this folder." else "This folder is empty.",
                        fontSize = 12.5.sp,
                        color = OneColors.TextMuted,
                        modifier = Modifier.padding(vertical = 8.dp)
                    )
                } else {
                    entries.forEachIndexed { idx, entry ->
                        if (idx > 0) HorizontalDivider(color = OneColors.BorderSubtle)
                        val isSelected = entry.path in selectedPaths
                        val icon = when (entry.kind) {
                            "folder" -> Icons.Outlined.Folder
                            "image" -> Icons.Outlined.Image
                            "video" -> Icons.Outlined.Movie
                            "audio" -> Icons.Outlined.AudioFile
                            "doc" -> Icons.Outlined.Description
                            "code" -> Icons.Outlined.Code
                            "archive" -> Icons.Outlined.FolderZip
                            else -> Icons.AutoMirrored.Outlined.InsertDriveFile
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(if (isSelected) OneColors.AccentContainer else androidx.compose.ui.graphics.Color.Transparent)
                                .clickable {
                                    if (selectedPaths.isNotEmpty()) {
                                        selectedPaths = if (isSelected) selectedPaths - entry.path else selectedPaths + entry.path
                                    } else if (entry.isDir) {
                                        searchQuery = ""
                                        loadDir(entry.path, "", kindFilter, sortBy, sortDesc)
                                    } else {
                                        menuEntry = entry
                                    }
                                }
                                .padding(vertical = 7.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            IconButton(
                                onClick = {
                                    selectedPaths = if (isSelected) selectedPaths - entry.path else selectedPaths + entry.path
                                },
                                modifier = Modifier.size(34.dp)
                            ) {
                                Icon(
                                    if (isSelected) Icons.Outlined.CheckBox else icon,
                                    contentDescription = null,
                                    tint = if (isSelected || entry.isDir) OneColors.Accent else OneColors.TextSecondary,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            Column(Modifier.weight(1f)) {
                                Text(
                                    entry.name,
                                    fontSize = 13.5.sp,
                                    fontWeight = if (entry.isDir) FontWeight.SemiBold else FontWeight.Medium,
                                    color = OneColors.TextPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                val sub = buildString {
                                    if (!entry.isDir) append(formatBytes(entry.sizeBytes))
                                    if (entry.modifiedMs > 0L) {
                                        if (isNotEmpty()) append(" · ")
                                        append(dateFmt.format(Date(entry.modifiedMs)))
                                    }
                                }
                                if (sub.isNotEmpty()) {
                                    Text(sub, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = OneColors.TextMuted)
                                }
                            }
                            if (!entry.isDir) {
                                IconButton(
                                    onClick = { scope.launch { client.fsDownloadFile(entry.path, entry.name) } },
                                    enabled = transfer == null,
                                    modifier = Modifier.size(36.dp)
                                ) {
                                    Icon(Icons.Outlined.Download, contentDescription = "Download", tint = OneColors.Accent, modifier = Modifier.size(18.dp))
                                }
                            }
                            IconButton(
                                onClick = { menuEntry = entry },
                                modifier = Modifier.size(36.dp)
                            ) {
                                Icon(Icons.Outlined.MoreVert, contentDescription = "More actions", tint = OneColors.TextSecondary, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
        }
    }

    // ======================== FILE / FOLDER ACTION DIALOG ========================
    menuEntry?.let { entry ->
        AlertDialog(
            onDismissRequest = { menuEntry = null },
            containerColor = OneColors.Surface,
            title = {
                Text(entry.name, color = OneColors.TextPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis, fontSize = 16.sp)
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        entry.path,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = OneColors.TextMuted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (!entry.isDir) {
                        Text(formatBytes(entry.sizeBytes), fontSize = 12.sp, color = OneColors.TextSecondary)
                    }
                    HorizontalDivider(color = OneColors.BorderSubtle, modifier = Modifier.padding(vertical = 6.dp))

                    @Composable
                    fun ActionRow(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, danger: Boolean = false, onClick: () -> Unit) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable(onClick = onClick)
                                .padding(horizontal = 8.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(icon, contentDescription = null, tint = if (danger) OneColors.Danger else OneColors.Accent, modifier = Modifier.size(19.dp))
                            Text(label, fontSize = 14.sp, color = if (danger) OneColors.Danger else OneColors.TextPrimary)
                        }
                    }

                    if (!entry.isDir) {
                        ActionRow("Download to Phone", Icons.Outlined.Download) {
                            menuEntry = null
                            scope.launch { client.fsDownloadFile(entry.path, entry.name) }
                        }
                    }
                    ActionRow("Open on PC", Icons.AutoMirrored.Outlined.OpenInNew) {
                        menuEntry = null
                        scope.launch {
                            val err = client.fsOpenOnPc(entry.path)
                            showNotice(if (err == null) "Opened on PC" else "Open failed: $err")
                        }
                    }
                    ActionRow("Rename", Icons.Outlined.Edit) {
                        menuEntry = null
                        renameTarget = entry
                        renameText = entry.name
                    }
                    ActionRow("Copy", Icons.Outlined.ContentCopy) {
                        menuEntry = null
                        clipboardPaths = listOf(entry.path)
                        clipboardMode = "copy"
                        showNotice("Navigate to target folder & tap Paste Here")
                    }
                    ActionRow("Move (Cut)", Icons.AutoMirrored.Outlined.DriveFileMove) {
                        menuEntry = null
                        clipboardPaths = listOf(entry.path)
                        clipboardMode = "move"
                        showNotice("Navigate to target folder & tap Paste Here")
                    }
                    ActionRow("Copy PC Path", Icons.Outlined.Link) {
                        menuEntry = null
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("PC Path", entry.path))
                        showNotice("Copied path to phone clipboard")
                    }
                    ActionRow("Delete", Icons.Outlined.Delete, danger = true) {
                        menuEntry = null
                        deleteTargets = listOf(entry.path)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { menuEntry = null }) { Text("Close") }
            }
        )
    }

    // New Folder Dialog
    if (showNewFolderDialog && currentPath != null) {
        AlertDialog(
            onDismissRequest = { showNewFolderDialog = false },
            containerColor = OneColors.Surface,
            title = { Text("New Folder", color = OneColors.TextPrimary) },
            text = {
                OutlinedTextField(
                    value = newFolderName,
                    onValueChange = { newFolderName = it },
                    label = { Text("Folder name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val dir = currentPath ?: return@Button
                        val name = newFolderName.trim()
                        showNewFolderDialog = false
                        if (name.isNotEmpty()) {
                            scope.launch {
                                val err = client.fsMkdir(dir, name)
                                if (err == null) {
                                    showNotice("Created '$name'")
                                    loadDir(dir)
                                } else showNotice("Error: $err")
                            }
                        }
                    },
                    enabled = newFolderName.isNotBlank()
                ) { Text("Create") }
            },
            dismissButton = {
                TextButton(onClick = { showNewFolderDialog = false }) { Text("Cancel") }
            }
        )
    }

    // Rename Dialog
    renameTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            containerColor = OneColors.Surface,
            title = { Text("Rename", color = OneColors.TextPrimary) },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    label = { Text("New name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val newName = renameText.trim()
                        renameTarget = null
                        if (newName.isNotEmpty() && newName != target.name) {
                            scope.launch {
                                val err = client.fsRename(target.path, newName)
                                if (err == null) {
                                    showNotice("Renamed to '$newName'")
                                    currentPath?.let { loadDir(it) }
                                } else showNotice("Rename failed: $err")
                            }
                        }
                    },
                    enabled = renameText.isNotBlank()
                ) { Text("Rename") }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) { Text("Cancel") }
            }
        )
    }

    // Delete Confirmation Dialog
    if (deleteTargets.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { deleteTargets = emptyList() },
            containerColor = OneColors.Surface,
            title = { Text("Delete ${deleteTargets.size} item(s)?", color = OneColors.Danger) },
            text = {
                Text(
                    "This permanently deletes the selected file(s) or folder(s) on your PC:\n${deleteTargets.take(3).joinToString("\n")}",
                    fontSize = 12.5.sp,
                    color = OneColors.TextSecondary
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val targets = deleteTargets
                        deleteTargets = emptyList()
                        scope.launch {
                            val err = client.fsDelete(targets)
                            if (err == null) {
                                showNotice("Deleted ${targets.size} item(s)")
                                selectedPaths = emptySet()
                                currentPath?.let { loadDir(it) }
                            } else showNotice("Delete failed: $err")
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = OneColors.Danger, contentColor = OneColors.TextPrimary)
                ) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { deleteTargets = emptyList() }) { Text("Cancel") }
            }
        )
    }
}

@Composable
fun CommandsScreen(client: OneControllClient) {
    val connected by client.connected.collectAsState()
    val commands by client.commands.collectAsState()
    var pendingConfirm by remember { mutableStateOf<RemoteCommand?>(null) }
    var showAddForm by remember { mutableStateOf(false) }
    var newName by remember { mutableStateOf("") }
    var newCmd by remember { mutableStateOf("") }
    var newDesc by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("PC Commands", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(
                    onClick = { client.requestCommands() },
                    enabled = connected,
                    modifier = Modifier.height(40.dp)
                ) { Text("Sync") }
                Button(
                    onClick = { showAddForm = !showAddForm },
                    enabled = connected,
                    shape = CircleShape,
                    modifier = Modifier.height(40.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = OneColors.Accent, contentColor = OneColors.TextOnAccent)
                ) {
                    Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(if (showAddForm) "Close" else "Custom", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }

        // Inline Add Custom Command form + 1-tap Presets
        if (showAddForm) {
            TonalCard {
                Text("Create Custom PC Command", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                Text("Tap a preset or enter any Windows command:", fontSize = 12.sp, color = OneColors.TextSecondary)

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    FilterChip(selected = false, onClick = { newName = "Open Chrome"; newCmd = "start chrome"; newDesc = "Launch Google Chrome" }, label = { Text("Chrome", fontSize = 11.5.sp) })
                    FilterChip(selected = false, onClick = { newName = "Task Manager"; newCmd = "taskmgr"; newDesc = "Open Task Manager" }, label = { Text("TaskMgr", fontSize = 11.5.sp) })
                    FilterChip(selected = false, onClick = { newName = "Sleep 30m"; newCmd = "shutdown /s /t 1800"; newDesc = "Shut down in 30 min" }, label = { Text("Timer 30m", fontSize = 11.5.sp) })
                }

                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    label = { Text("Label (e.g. Launch Steam)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = newCmd,
                    onValueChange = { newCmd = it },
                    label = { Text("Windows command (e.g. start steam://)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = newDesc,
                    onValueChange = { newDesc = it },
                    label = { Text("Description (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Button(
                    onClick = {
                        client.addCommand(newName.trim(), newCmd.trim(), newDesc.trim())
                        newName = ""
                        newCmd = ""
                        newDesc = ""
                        showAddForm = false
                    },
                    enabled = connected && newName.isNotBlank() && newCmd.isNotBlank(),
                    modifier = Modifier.fillMaxWidth().height(46.dp),
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(containerColor = OneColors.Accent, contentColor = OneColors.TextOnAccent)
                ) {
                    Text("Save Custom Command", fontWeight = FontWeight.SemiBold)
                }
            }
        }

        // Inline two-tap safety confirmation for destructive power commands
        pendingConfirm?.let { cmd ->
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = OneColors.DangerBg,
                border = BorderStroke(1.dp, OneColors.DangerBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Run '${cmd.name}' on your PC?", fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { pendingConfirm = null },
                            modifier = Modifier.weight(1f).height(44.dp)
                        ) { Text("Cancel") }
                        Button(
                            onClick = {
                                client.runCommand(cmd.id)
                                pendingConfirm = null
                            },
                            modifier = Modifier.weight(1f).height(44.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = OneColors.Danger, contentColor = OneColors.Canvas)
                        ) { Text("Confirm", fontWeight = FontWeight.SemiBold) }
                    }
                }
            }
        }

        if (commands.isEmpty()) {
            TonalCard {
                Text(
                    if (connected) "Tap + Custom above or enable commands on your Windows PC and tap Sync." else "Connect to your PC to run Lock, Sleep, Shutdown, and custom commands.",
                    fontSize = 13.sp,
                    color = OneColors.TextMuted
                )
            }
        } else {
            commands.forEach { cmd ->
                TonalCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(cmd.name, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                            if (cmd.description.isNotBlank()) {
                                Text(cmd.description, fontSize = 12.sp, color = OneColors.TextMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (!cmd.builtin) {
                                IconButton(onClick = { client.deleteCommand(cmd.id) }, enabled = connected) {
                                    Icon(Icons.Outlined.Delete, contentDescription = "Delete", tint = OneColors.TextMuted)
                                }
                            }
                            Button(
                                onClick = {
                                    if (cmd.destructive) pendingConfirm = cmd else client.runCommand(cmd.id)
                                },
                                enabled = connected,
                                modifier = Modifier.height(44.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (cmd.destructive) OneColors.DangerBg else OneColors.SurfaceHigh,
                                    contentColor = if (cmd.destructive) OneColors.Danger else OneColors.TextPrimary
                                )
                            ) { Text("Run", fontWeight = FontWeight.SemiBold) }
                        }
                    }
                }
            }
        }
    }
}
