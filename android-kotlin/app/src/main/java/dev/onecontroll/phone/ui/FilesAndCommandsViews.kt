package dev.onecontroll.phone.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.onecontroll.phone.net.OneControllClient
import dev.onecontroll.phone.net.RemoteCommand
import dev.onecontroll.phone.net.formatBytes
import dev.onecontroll.phone.theme.OneColors
import kotlinx.coroutines.launch

@Composable
fun FilesScreen(client: OneControllClient) {
    val scope = rememberCoroutineScope()
    val connected by client.connected.collectAsState()
    val remoteFiles by client.remoteFiles.collectAsState()
    val transfer by client.transfer.collectAsState()

    // Native Android multi-file picker (photos, videos, PDFs, APKs, anything!)
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            scope.launch {
                for (uri in uris) {
                    client.uploadUri(uri)
                }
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
        // Send any files from phone to PC
        TonalCard {
            Text("Send files to PC", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
            Text("Pick photos, videos, PDFs, or any files (up to 2 GB streaming over Wi-Fi).", fontSize = 12.5.sp, color = OneColors.TextSecondary)
            Button(
                onClick = { filePicker.launch(arrayOf("*/*")) },
                enabled = connected && transfer == null,
                modifier = Modifier.fillMaxWidth().height(48.dp),
                shape = CircleShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = OneColors.Accent,
                    contentColor = OneColors.TextOnAccent,
                    disabledContainerColor = OneColors.SurfaceHigh,
                    disabledContentColor = OneColors.TextMuted
                )
            ) {
                Text("Pick Files to Send", fontWeight = FontWeight.SemiBold)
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

        // PC Shared Folder list
        TonalCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("PC shared folder", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                OutlinedButton(
                    onClick = { scope.launch { client.refreshFiles() } },
                    enabled = connected,
                    modifier = Modifier.height(40.dp)
                ) {
                    Text("Refresh")
                }
            }

            if (remoteFiles.isEmpty()) {
                Text(
                    if (connected) "Drop files into Downloads\\OneControll on your PC and tap Refresh." else "Connect to your PC to browse and download files.",
                    fontSize = 12.5.sp,
                    color = OneColors.TextMuted
                )
            } else {
                remoteFiles.forEach { file ->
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
                            Column(Modifier.weight(1f).padding(end = 8.dp)) {
                                Text(file.name, fontWeight = FontWeight.Medium, color = OneColors.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(formatBytes(file.sizeBytes), fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = OneColors.TextMuted)
                            }
                            FilledTonalButton(
                                onClick = { scope.launch { client.downloadFile(file.name) } },
                                enabled = transfer == null,
                                modifier = Modifier.height(40.dp)
                            ) {
                                Text("Save")
                            }
                        }
                    }
                }
            }
        }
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
