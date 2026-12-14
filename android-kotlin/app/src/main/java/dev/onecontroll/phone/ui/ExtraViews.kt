package dev.onecontroll.phone.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Reply
import androidx.compose.material.icons.automirrored.outlined.VolumeOff
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.onecontroll.phone.net.OneControllClient
import dev.onecontroll.phone.net.RemoteCommand
import dev.onecontroll.phone.theme.OneColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@Composable
fun AiCodingScreen(client: OneControllClient) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences("onecontroll_ai_prefs", Context.MODE_PRIVATE) }
    val connected by client.connected.collectAsState()
    val sessions by client.aiCodingSessions.collectAsState()
    val approvals by client.aiApprovals.collectAsState()
    val prompts by client.aiPromptResults.collectAsState()
    val hooksStatus by client.aiHooksStatus.collectAsState()
    val availableModels by client.aiAvailableModels.collectAsState()

    var replyMap by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var promptInput by remember { mutableStateOf("") }
    var selectedTool by remember { mutableStateOf("auto") }
    var selectedModel by remember { mutableStateOf(prefs.getString("ai_model", "default") ?: "default") }
    var selectedEffort by remember { mutableStateOf(prefs.getString("ai_effort", "medium") ?: "medium") }
    var expandedResultIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var expandedThreadIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var activeReplyChatId by remember { mutableStateOf<String?>(null) }
    var inlineReplyText by remember { mutableStateOf("") }
    var inlineReplyAttachments by remember { mutableStateOf<List<Pair<Uri, String>>>(emptyList()) }
    var copiedResultId by remember { mutableStateOf<String?>(null) }
    var historyMenuExpanded by remember { mutableStateOf(false) }
    var modelMenuExpanded by remember { mutableStateOf(false) }
    var showToolsAndHooks by remember { mutableStateOf(false) }
    var showCwdField by remember { mutableStateOf(false) }
    var customCwd by remember { mutableStateOf(prefs.getString("ai_cwd", "") ?: "") }
    var pendingAttachments by remember { mutableStateOf<List<Pair<Uri, String>>>(emptyList()) }
    var uploadingAttachments by remember { mutableStateOf(false) }

    val pickAiFilesLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            val added = uris.map { u ->
                val name = context.contentResolver.query(u, null, null, null, null)?.use { c ->
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (c.moveToFirst() && idx >= 0) c.getString(idx) else null
                } ?: u.lastPathSegment?.substringAfterLast('/') ?: "file"
                u to name
            }
            pendingAttachments = (pendingAttachments + added).distinctBy { it.first }.take(5)
        }
    }

    val pickReplyFilesLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            val added = uris.map { u ->
                val name = context.contentResolver.query(u, null, null, null, null)?.use { c ->
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (c.moveToFirst() && idx >= 0) c.getString(idx) else null
                } ?: u.lastPathSegment?.substringAfterLast('/') ?: "file"
                u to name
            }
            inlineReplyAttachments = (inlineReplyAttachments + added).distinctBy { it.first }.take(5)
        }
    }

    var savedHistory by remember {
        val raw = prefs.getString("ai_cmd_history", "") ?: ""
        val parsed = raw.split("\u001E").map { it.trim() }.filter { it.isNotEmpty() }
        mutableStateOf(parsed)
    }

    fun recordHistory(cmd: String) {
        val clean = cmd.trim()
        if (clean.isEmpty()) return
        val updated = (listOf(clean) + savedHistory.filterNot { it == clean }).take(25)
        savedHistory = updated
        prefs.edit().putString("ai_cmd_history", updated.joinToString("\u001E")).apply()
    }

    fun clearHistory() {
        savedHistory = emptyList()
        prefs.edit().remove("ai_cmd_history").apply()
    }

    // Merge local saved history with live PC prompt history (deduplicated)
    val combinedHistory = remember(savedHistory, prompts) {
        val seen = LinkedHashSet<String>()
        prompts.forEach { if (it.prompt.isNotBlank()) seen.add(it.prompt.trim()) }
        savedHistory.forEach { if (it.isNotBlank()) seen.add(it.trim()) }
        seen.toList().take(25)
    }

    LaunchedEffect(copiedResultId) {
        if (copiedResultId != null) {
            kotlinx.coroutines.delay(1800)
            copiedResultId = null
        }
    }

    val toolOptions = remember {
        listOf(
            "auto" to "Auto",
            "antigravity" to "Antigravity",
            "claude" to "Claude",
            "codex" to "Codex",
            "ollama" to "Ollama",
        )
    }

    val effortOptions = remember {
        listOf(
            "low" to "Low",
            "medium" to "Mid",
            "high" to "High",
        )
    }

    LaunchedEffect(connected) {
        if (connected) client.requestAiCoding()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    "AI Coding",
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = OneColors.TextPrimary
                )
                Text(
                    if (connected) "Remote commands, model effort & approval alerts" else "Connect to PC to control AI tools",
                    fontSize = 12.sp,
                    color = OneColors.TextSecondary
                )
            }
            FilledTonalIconButton(
                onClick = { if (connected) client.requestAiCoding() },
                enabled = connected,
                modifier = Modifier.size(44.dp)
            ) {
                Icon(Icons.Outlined.Refresh, contentDescription = "Refresh AI status", tint = OneColors.Accent)
            }
        }

        // 1. Pending Remote Approvals (Accept / Reject / Custom)
        if (approvals.isNotEmpty()) {
            TonalCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Needs Your Input (${approvals.size})",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = OneColors.Warning
                    )
                }
                approvals.forEach { apr ->
                    val replyText = replyMap[apr.id] ?: ""
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = OneColors.Canvas,
                        border = BorderStroke(1.dp, OneColors.AccentBorder),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(apr.tool, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = OneColors.Accent)
                                Text(apr.createdAt, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = OneColors.TextMuted)
                            }
                            Text(apr.title, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                            if (apr.detail.isNotEmpty()) {
                                Text(apr.detail, fontSize = 12.5.sp, color = OneColors.TextSecondary)
                            }
                            OutlinedTextField(
                                value = replyText,
                                onValueChange = { v -> replyMap = replyMap + (apr.id to v) },
                                placeholder = { Text("Custom instruction or answer...", fontSize = 12.5.sp) },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                                Button(
                                    onClick = { client.respondAiApproval(apr.id, "allow", replyText.ifBlank { null }) },
                                    modifier = Modifier.weight(1f).height(44.dp),
                                    contentPadding = PaddingValues(horizontal = 6.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = OneColors.Accent, contentColor = OneColors.TextOnAccent)
                                ) { Text("Accept", fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }
                                OutlinedButton(
                                    onClick = { client.respondAiApproval(apr.id, "deny", replyText.ifBlank { null }) },
                                    modifier = Modifier.weight(1f).height(44.dp),
                                    contentPadding = PaddingValues(horizontal = 6.dp),
                                    border = BorderStroke(1.dp, OneColors.DangerBorder)
                                ) { Text("Reject", fontSize = 12.sp, color = OneColors.Danger) }
                                FilledTonalButton(
                                    onClick = {
                                        val msg = replyText.trim().ifBlank { "Continue with best judgment" }
                                        client.respondAiApproval(apr.id, "custom", msg)
                                    },
                                    modifier = Modifier.weight(1.1f).height(44.dp),
                                    contentPadding = PaddingValues(horizontal = 6.dp)
                                ) { Text("Custom", fontSize = 12.sp) }
                            }
                        }
                    }
                }
            }
        }

        // 2. Command AI on PC (Tool + Effort + History Dropdown + Prompt)
        TonalCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "Command AI",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = OneColors.TextPrimary
                )
                Box {
                    OutlinedButton(
                        onClick = { historyMenuExpanded = true },
                        enabled = combinedHistory.isNotEmpty(),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.height(34.dp),
                        border = BorderStroke(1.dp, OneColors.BorderSubtle)
                    ) {
                        Icon(
                            Icons.Outlined.History,
                            contentDescription = "Command history",
                            tint = if (combinedHistory.isNotEmpty()) OneColors.Accent else OneColors.TextMuted,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(Modifier.width(5.dp))
                        Text(
                            if (combinedHistory.isEmpty()) "History" else "History (${combinedHistory.size})",
                            fontSize = 12.sp,
                            color = if (combinedHistory.isNotEmpty()) OneColors.TextPrimary else OneColors.TextMuted
                        )
                        Icon(
                            Icons.Outlined.ArrowDropDown,
                            contentDescription = null,
                            tint = OneColors.TextSecondary,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    DropdownMenu(
                        expanded = historyMenuExpanded,
                        onDismissRequest = { historyMenuExpanded = false },
                        modifier = Modifier.background(OneColors.Surface)
                    ) {
                        combinedHistory.forEach { cmd ->
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        cmd,
                                        fontSize = 13.sp,
                                        color = OneColors.TextPrimary,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                                onClick = {
                                    promptInput = cmd
                                    historyMenuExpanded = false
                                }
                            )
                        }
                        if (savedHistory.isNotEmpty()) {
                            HorizontalDivider(color = OneColors.BorderSubtle)
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        "Clear command history",
                                        fontSize = 12.5.sp,
                                        color = OneColors.Danger
                                    )
                                },
                                leadingIcon = {
                                    Icon(
                                        Icons.Outlined.DeleteOutline,
                                        contentDescription = null,
                                        tint = OneColors.Danger,
                                        modifier = Modifier.size(16.dp)
                                    )
                                },
                                onClick = {
                                    clearHistory()
                                    historyMenuExpanded = false
                                }
                            )
                        }
                    }
                }
            }

            // Tool selector
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.horizontalScroll(rememberScrollState())
            ) {
                toolOptions.forEach { (id, label) ->
                    FilterChip(
                        selected = selectedTool == id,
                        onClick = {
                            selectedTool = id
                            selectedModel = "default"
                            prefs.edit().putString("ai_model", "default").apply()
                        },
                        label = { Text(label, fontSize = 12.sp) }
                    )
                }
            }

            // Model dropdown (live from PC) + Effort selector
            val filteredModels = remember(availableModels, selectedTool) {
                when (selectedTool) {
                    "antigravity" -> availableModels.filter { it.tool.equals("Antigravity", ignoreCase = true) }
                    "ollama" -> availableModels.filter { it.tool.equals("Ollama", ignoreCase = true) }
                    "auto" -> availableModels
                    else -> emptyList()
                }
            }
            val selectedModelLabel = remember(selectedModel, filteredModels) {
                if (selectedModel == "default") "Default Model"
                else filteredModels.firstOrNull { it.id == selectedModel }?.label ?: "Default Model"
            }

            if (filteredModels.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Model", fontSize = 12.sp, color = OneColors.TextSecondary)
                    Box {
                        OutlinedButton(
                            onClick = { modelMenuExpanded = true },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            modifier = Modifier.height(34.dp),
                            border = BorderStroke(1.dp, OneColors.AccentBorder)
                        ) {
                            Text(
                                selectedModelLabel,
                                fontSize = 12.sp,
                                color = OneColors.TextPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(Modifier.width(4.dp))
                            Icon(
                                Icons.Outlined.ArrowDropDown,
                                contentDescription = "Pick model",
                                tint = OneColors.Accent,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                        DropdownMenu(
                            expanded = modelMenuExpanded,
                            onDismissRequest = { modelMenuExpanded = false },
                            modifier = Modifier.background(OneColors.Surface)
                        ) {
                            DropdownMenuItem(
                                text = { Text("Default (PC Setting)", fontSize = 13.sp, color = OneColors.TextPrimary) },
                                onClick = {
                                    selectedModel = "default"
                                    prefs.edit().putString("ai_model", "default").apply()
                                    modelMenuExpanded = false
                                }
                            )
                            HorizontalDivider(color = OneColors.BorderSubtle)
                            filteredModels.forEach { m ->
                                DropdownMenuItem(
                                    text = {
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(m.label, fontSize = 13.sp, color = OneColors.TextPrimary)
                                            if (selectedTool == "auto") {
                                                Text(m.tool, fontSize = 11.sp, color = OneColors.TextMuted)
                                            }
                                        }
                                    },
                                    onClick = {
                                        selectedModel = m.id
                                        prefs.edit().putString("ai_model", m.id).apply()
                                        modelMenuExpanded = false
                                    }
                                )
                            }
                        }
                    }
                }
            }

            // Reasoning effort selector (Low / Mid / High)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Effort", fontSize = 12.sp, color = OneColors.TextSecondary)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    effortOptions.forEach { (id, label) ->
                        FilterChip(
                            selected = selectedEffort == id,
                            onClick = {
                                selectedEffort = id
                                prefs.edit().putString("ai_effort", id).apply()
                            },
                            label = { Text(label, fontSize = 11.5.sp) }
                        )
                    }
                }
            }

            OutlinedTextField(
                value = promptInput,
                onValueChange = { promptInput = it },
                placeholder = { Text("Ask AI to inspect, fix, run tests, or summarize...", fontSize = 13.sp) },
                minLines = 2,
                maxLines = 4,
                enabled = connected,
                modifier = Modifier.fillMaxWidth()
            )

            // Attach Pics / PDFs + Optional Project Folder (CWD) row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    onClick = { pickAiFilesLauncher.launch(arrayOf("image/*", "application/pdf")) },
                    enabled = connected && !uploadingAttachments,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    modifier = Modifier.height(36.dp),
                    border = BorderStroke(1.dp, OneColors.BorderSubtle)
                ) {
                    Icon(Icons.Outlined.AttachFile, contentDescription = null, tint = OneColors.Accent, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("Pic / PDF", fontSize = 12.sp, color = OneColors.TextPrimary)
                }
                OutlinedButton(
                    onClick = { showCwdField = !showCwdField },
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    modifier = Modifier.height(36.dp),
                    border = BorderStroke(
                        1.dp,
                        if (customCwd.isNotBlank()) OneColors.AccentBorder else OneColors.BorderSubtle
                    )
                ) {
                    Icon(Icons.Outlined.FolderOpen, contentDescription = null, tint = if (customCwd.isNotBlank()) OneColors.Accent else OneColors.TextSecondary, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(
                        if (customCwd.isNotBlank()) customCwd.substringAfterLast('\\').ifBlank { "Folder" } else "Folder",
                        fontSize = 12.sp,
                        color = OneColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            if (showCwdField) {
                OutlinedTextField(
                    value = customCwd,
                    onValueChange = {
                        customCwd = it
                        prefs.edit().putString("ai_cwd", it).apply()
                    },
                    label = { Text("PC Working Folder (optional)", fontSize = 12.sp) },
                    placeholder = { Text("e.g. J:\\Projects\\MyApp", fontSize = 12.sp) },
                    singleLine = true,
                    trailingIcon = {
                        if (customCwd.isNotEmpty()) {
                            IconButton(onClick = {
                                customCwd = ""
                                prefs.edit().remove("ai_cwd").apply()
                            }) {
                                Icon(Icons.Outlined.Close, contentDescription = "Clear folder", modifier = Modifier.size(16.dp))
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
            }

            if (pendingAttachments.isNotEmpty()) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                ) {
                    pendingAttachments.forEach { (uri, name) ->
                        InputChip(
                            selected = true,
                            onClick = { pendingAttachments = pendingAttachments.filterNot { it.first == uri } },
                            label = { Text(name, fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            trailingIcon = {
                                Icon(Icons.Outlined.Close, contentDescription = "Remove", modifier = Modifier.size(14.dp))
                            }
                        )
                    }
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.horizontalScroll(rememberScrollState())
            ) {
                listOf(
                    "Summarize git status & recent changes",
                    "Check build errors and summarize fixes",
                    "Run tests and summarize results"
                ).forEach { preset ->
                    AssistChip(
                        onClick = { promptInput = preset },
                        enabled = connected,
                        label = { Text(preset, fontSize = 11.5.sp) }
                    )
                }
            }

            Button(
                onClick = {
                    val p = promptInput.trim()
                    val filesToUpload = pendingAttachments
                    if (p.isNotEmpty() || filesToUpload.isNotEmpty()) {
                        if (p.isNotEmpty()) recordHistory(p)
                        promptInput = ""
                        pendingAttachments = emptyList()
                        scope.launch {
                            val uploadedPaths = mutableListOf<String>()
                            if (filesToUpload.isNotEmpty()) {
                                uploadingAttachments = true
                                for ((uri, _) in filesToUpload) {
                                    val res = client.uploadAiAttachment(uri)
                                    if (res != null) uploadedPaths.add(res.first)
                                }
                                uploadingAttachments = false
                            }
                            client.runAiPrompt(
                                tool = selectedTool,
                                prompt = p,
                                cwd = customCwd.trim().takeIf { it.isNotEmpty() },
                                model = selectedModel.takeIf { it != "default" },
                                effort = selectedEffort,
                                attachments = uploadedPaths
                            )
                        }
                    }
                },
                enabled = connected && !uploadingAttachments && (promptInput.isNotBlank() || pendingAttachments.isNotEmpty()),
                modifier = Modifier.fillMaxWidth().height(48.dp),
                colors = ButtonDefaults.buttonColors(containerColor = OneColors.Accent, contentColor = OneColors.TextOnAccent)
            ) {
                if (uploadingAttachments) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = OneColors.TextOnAccent)
                    Spacer(Modifier.width(8.dp))
                    Text("Uploading attachments...", fontWeight = FontWeight.SemiBold)
                } else {
                    Icon(Icons.Outlined.AutoAwesome, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Run Command & Summarize", fontWeight = FontWeight.SemiBold)
                }
            }
        }

        // 3. Threaded AI Chats & Results (Reply in same chat, Stop, Thread view, Copy, Re-run, Delete)
        if (prompts.isNotEmpty()) {
            TonalCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Chats (${prompts.size})",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = OneColors.TextPrimary
                    )
                    if (prompts.size > 1) {
                        TextButton(
                            onClick = { client.clearAiPrompts() },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Text("Clear all", fontSize = 12.sp, color = OneColors.TextSecondary)
                        }
                    }
                }

                prompts.forEachIndexed { idx, pr ->
                    if (idx > 0) HorizontalDivider(color = OneColors.BorderSubtle)
                    val expanded = pr.id in expandedResultIds
                    val threadOpen = pr.id in expandedThreadIds
                    val replyingHere = activeReplyChatId == pr.id
                    val isCopied = copiedResultId == pr.id
                    val copyPayload = if (pr.rawOutput.isNotBlank()) pr.rawOutput else pr.summary
                    val turnCount = (pr.turns.count { it.role == "user" }).coerceAtLeast(1)
                    val modelMeta = buildString {
                        append(pr.model.ifBlank { pr.tool })
                        if (pr.effort.isNotBlank()) {
                            append(" · ")
                            append(pr.effort)
                        }
                    }

                    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                        // Top metadata row: Model/Effort pill + Turn count + Status/Stop + Copy/Delete
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                modifier = Modifier.weight(1f),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Surface(
                                    shape = CircleShape,
                                    color = OneColors.AccentContainer,
                                    border = BorderStroke(1.dp, OneColors.AccentBorder)
                                ) {
                                    Text(
                                        text = modelMeta,
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = OneColors.Accent,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                    )
                                }
                                if (turnCount > 1) {
                                    Text(
                                        "${turnCount}t",
                                        fontSize = 10.5.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = OneColors.TextSecondary
                                    )
                                }
                                if (pr.status == "running") {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(13.dp),
                                        strokeWidth = 2.dp,
                                        color = OneColors.Accent
                                    )
                                    TextButton(
                                        onClick = { client.stopAiPrompt(pr.id) },
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                        modifier = Modifier.height(26.dp)
                                    ) {
                                        Text("Stop", fontSize = 11.sp, color = OneColors.Danger, fontWeight = FontWeight.SemiBold)
                                    }
                                } else {
                                    val secStr = if (pr.durationMs > 0) String.format("%.1fs", pr.durationMs / 1000f) else ""
                                    Text(
                                        if (pr.status == "error") "Error" else secStr.ifEmpty { "Done" },
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = if (pr.status == "error") OneColors.Danger else OneColors.Success
                                    )
                                }
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(
                                    onClick = {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        cm.setPrimaryClip(ClipData.newPlainText("AI Result", copyPayload))
                                        copiedResultId = pr.id
                                    },
                                    enabled = copyPayload.isNotBlank(),
                                    modifier = Modifier.size(34.dp)
                                ) {
                                    Icon(
                                        if (isCopied) Icons.Outlined.Check else Icons.Outlined.ContentCopy,
                                        contentDescription = "Copy result",
                                        tint = if (isCopied) OneColors.Success else OneColors.TextSecondary,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        if (activeReplyChatId == pr.id) activeReplyChatId = null
                                        client.deleteAiPrompt(pr.id)
                                    },
                                    modifier = Modifier.size(34.dp)
                                ) {
                                    Icon(
                                        Icons.Outlined.DeleteOutline,
                                        contentDescription = "Delete chat",
                                        tint = OneColors.TextMuted,
                                        modifier = Modifier.size(17.dp)
                                    )
                                }
                            }
                        }

                        // Latest prompt (or full conversation thread when expanded)
                        if (threadOpen && pr.turns.isNotEmpty()) {
                            Column(
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(OneColors.Canvas)
                                    .padding(10.dp)
                            ) {
                                pr.turns.forEachIndexed { tIdx, turn ->
                                    if (tIdx > 0) HorizontalDivider(color = OneColors.BorderSubtle)
                                    val isUser = turn.role == "user"
                                    val isErr = turn.role == "error"
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text(
                                            if (isUser) "You" else if (isErr) "Error" else pr.model.ifBlank { pr.tool },
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = if (isUser) OneColors.Accent else if (isErr) OneColors.Danger else OneColors.TextSecondary
                                        )
                                        Text(
                                            turn.timestamp,
                                            fontSize = 10.5.sp,
                                            fontFamily = FontFamily.Monospace,
                                            color = OneColors.TextMuted
                                        )
                                    }
                                    Text(
                                        text = if (!isUser && !expanded && turn.summary.isNotBlank()) turn.summary else turn.text,
                                        fontSize = 12.5.sp,
                                        lineHeight = 18.sp,
                                        color = if (isErr) OneColors.Danger else OneColors.TextPrimary
                                    )
                                }
                            }
                        } else {
                            Text(
                                pr.prompt,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.Medium,
                                color = OneColors.TextSecondary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )

                            if (pr.attachments.isNotEmpty()) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    modifier = Modifier.horizontalScroll(rememberScrollState())
                                ) {
                                    pr.attachments.forEach { fname ->
                                        Surface(
                                            shape = CircleShape,
                                            color = OneColors.Canvas,
                                            border = BorderStroke(1.dp, OneColors.BorderSubtle)
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                            ) {
                                                Icon(Icons.Outlined.AttachFile, contentDescription = null, tint = OneColors.Accent, modifier = Modifier.size(12.dp))
                                                Spacer(Modifier.width(3.dp))
                                                Text(fname, fontSize = 11.sp, color = OneColors.TextSecondary)
                                            }
                                        }
                                    }
                                }
                            }

                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = OneColors.Canvas,
                                border = BorderStroke(
                                    1.dp,
                                    if (pr.status == "error") OneColors.DangerBorder else OneColors.BorderSubtle
                                ),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = if (expanded && pr.rawOutput.isNotBlank()) pr.rawOutput else pr.summary,
                                    fontSize = 13.sp,
                                    lineHeight = 19.sp,
                                    color = if (pr.status == "error") OneColors.Danger else OneColors.TextPrimary,
                                    modifier = Modifier.padding(11.dp)
                                )
                            }
                        }

                        if (pr.storedAt.isNotBlank()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                        cm.setPrimaryClip(ClipData.newPlainText("Chat Path", pr.storedAt))
                                        copiedResultId = pr.id
                                    },
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(Icons.Outlined.FolderOpen, contentDescription = null, tint = OneColors.TextMuted, modifier = Modifier.size(13.dp))
                                Text(
                                    "Saved: ${pr.storedAt}",
                                    fontSize = 10.5.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = OneColors.TextMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }

                        // Action row: Reply (continue same chat), Thread toggle, Full output, Re-run
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                                FilledTonalButton(
                                    onClick = {
                                        if (replyingHere) {
                                            activeReplyChatId = null
                                        } else {
                                            activeReplyChatId = pr.id
                                            inlineReplyText = ""
                                            inlineReplyAttachments = emptyList()
                                        }
                                    },
                                    enabled = connected && pr.status != "running",
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                    modifier = Modifier.height(32.dp)
                                ) {
                                    Icon(Icons.AutoMirrored.Outlined.Reply, contentDescription = null, modifier = Modifier.size(14.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(if (replyingHere) "Close" else "Reply", fontSize = 11.5.sp)
                                }
                                if (pr.turns.size > 2) {
                                    TextButton(
                                        onClick = {
                                            expandedThreadIds = if (threadOpen) expandedThreadIds - pr.id else expandedThreadIds + pr.id
                                        },
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                        modifier = Modifier.height(32.dp)
                                    ) {
                                        Text(
                                            if (threadOpen) "Latest" else "Thread (${turnCount})",
                                            fontSize = 11.5.sp,
                                            color = OneColors.TextSecondary
                                        )
                                    }
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                                if (pr.status == "done" && pr.rawOutput.length > pr.summary.length) {
                                    TextButton(
                                        onClick = {
                                            expandedResultIds = if (expanded) expandedResultIds - pr.id else expandedResultIds + pr.id
                                        },
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                        modifier = Modifier.height(32.dp)
                                    ) {
                                        Text(
                                            if (expanded) "Summary" else "Full",
                                            fontSize = 11.5.sp,
                                            color = OneColors.Accent
                                        )
                                    }
                                }
                                TextButton(
                                    onClick = {
                                        client.runAiPrompt(
                                            tool = pr.tool,
                                            prompt = pr.prompt,
                                            cwd = customCwd.trim().takeIf { it.isNotEmpty() },
                                            model = selectedModel.takeIf { it != "default" },
                                            effort = selectedEffort,
                                            replyToId = pr.id
                                        )
                                    },
                                    enabled = connected && pr.status != "running",
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                    modifier = Modifier.height(32.dp)
                                ) {
                                    Text("Re-run", fontSize = 11.5.sp, color = OneColors.TextSecondary)
                                }
                            }
                        }

                        // Inline Reply Composer (continues this exact chat!)
                        if (replyingHere) {
                            Column(
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(OneColors.Canvas)
                                    .padding(10.dp)
                            ) {
                                OutlinedTextField(
                                    value = inlineReplyText,
                                    onValueChange = { inlineReplyText = it },
                                    placeholder = { Text("Continue this chat...", fontSize = 12.5.sp) },
                                    minLines = 1,
                                    maxLines = 3,
                                    enabled = connected && !uploadingAttachments,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                if (inlineReplyAttachments.isNotEmpty()) {
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                                    ) {
                                        inlineReplyAttachments.forEach { (uri, name) ->
                                            InputChip(
                                                selected = true,
                                                onClick = { inlineReplyAttachments = inlineReplyAttachments.filterNot { it.first == uri } },
                                                label = { Text(name, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                                trailingIcon = { Icon(Icons.Outlined.Close, contentDescription = "Remove", modifier = Modifier.size(13.dp)) }
                                            )
                                        }
                                    }
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    OutlinedButton(
                                        onClick = { pickReplyFilesLauncher.launch(arrayOf("image/*", "application/pdf")) },
                                        enabled = connected && !uploadingAttachments,
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                        modifier = Modifier.height(36.dp),
                                        border = BorderStroke(1.dp, OneColors.BorderSubtle)
                                    ) {
                                        Icon(Icons.Outlined.AttachFile, contentDescription = null, tint = OneColors.Accent, modifier = Modifier.size(15.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("Attach", fontSize = 11.5.sp, color = OneColors.TextPrimary)
                                    }
                                    Button(
                                        onClick = {
                                            val reply = inlineReplyText.trim()
                                            val files = inlineReplyAttachments
                                            if (reply.isNotEmpty() || files.isNotEmpty()) {
                                                if (reply.isNotEmpty()) recordHistory(reply)
                                                inlineReplyText = ""
                                                inlineReplyAttachments = emptyList()
                                                activeReplyChatId = null
                                                scope.launch {
                                                    val uploaded = mutableListOf<String>()
                                                    if (files.isNotEmpty()) {
                                                        uploadingAttachments = true
                                                        for ((u, _) in files) {
                                                            val res = client.uploadAiAttachment(u)
                                                            if (res != null) uploaded.add(res.first)
                                                        }
                                                        uploadingAttachments = false
                                                    }
                                                    client.runAiPrompt(
                                                        tool = pr.tool,
                                                        prompt = reply,
                                                        cwd = customCwd.trim().takeIf { it.isNotEmpty() },
                                                        model = selectedModel.takeIf { it != "default" },
                                                        effort = selectedEffort,
                                                        attachments = uploaded,
                                                        replyToId = pr.id
                                                    )
                                                }
                                            }
                                        },
                                        enabled = connected && !uploadingAttachments && (inlineReplyText.isNotBlank() || inlineReplyAttachments.isNotEmpty()),
                                        modifier = Modifier.height(36.dp),
                                        contentPadding = PaddingValues(horizontal = 14.dp),
                                        colors = ButtonDefaults.buttonColors(containerColor = OneColors.Accent, contentColor = OneColors.TextOnAccent)
                                    ) {
                                        Text("Send Reply", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // 4. Compact Collapsible Tools & Hooks Section (keeps focus on Commands & Results)
        TonalCard {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showToolsAndHooks = !showToolsAndHooks },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "PC Tools & Hooks (${sessions.size})",
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = OneColors.TextPrimary
                    )
                    Text(
                        hooksStatus,
                        fontSize = 11.5.sp,
                        color = OneColors.TextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Icon(
                    if (showToolsAndHooks) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = "Toggle tools and hooks",
                    tint = OneColors.TextSecondary
                )
            }

            if (showToolsAndHooks) {
                HorizontalDivider(color = OneColors.BorderSubtle)
                if (sessions.isEmpty()) {
                    Text(
                        "No active local AI coding tools detected yet.",
                        fontSize = 12.5.sp,
                        color = OneColors.TextMuted
                    )
                } else {
                    sessions.forEachIndexed { idx, s ->
                        if (idx > 0) HorizontalDivider(color = OneColors.BorderSubtle)
                        val isActive = s.status == "active"
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Box(
                                        modifier = Modifier
                                            .size(8.dp)
                                            .clip(CircleShape)
                                            .background(if (isActive) OneColors.Success else OneColors.TextMuted)
                                    )
                                    Text(s.tool, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                                    Text(s.model, fontSize = 11.5.sp, color = OneColors.Accent)
                                }
                                Text(
                                    "${s.title} · ${s.detail}",
                                    fontSize = 12.sp,
                                    color = OneColors.TextSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Text(s.updatedAgo, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = OneColors.TextMuted)
                        }
                    }
                }

                HorizontalDivider(color = OneColors.BorderSubtle)
                Text(
                    "Hooks forward Claude Code, Cursor, and CLI agent prompts to your phone for Accept / Reject / Custom input.",
                    fontSize = 12.sp,
                    color = OneColors.TextSecondary
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = { client.installAiHooks() },
                        enabled = connected,
                        modifier = Modifier.weight(1f).height(44.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = OneColors.Accent, contentColor = OneColors.TextOnAccent)
                    ) { Text("Install Hooks", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold) }
                    FilledTonalButton(
                        onClick = { client.testAiApproval() },
                        enabled = connected,
                        modifier = Modifier.weight(1f).height(44.dp)
                    ) { Text("Test Alert", fontSize = 12.5.sp) }
                }
            }
        }
    }
}

@Composable
fun AudioMixerScreen(client: OneControllClient) {
    val connected by client.connected.collectAsState()
    val masterVol by client.volumeLevel.collectAsState()
    val masterMuted by client.volumeMuted.collectAsState()
    val sessions by client.audioSessions.collectAsState()

    var masterSlider by remember { mutableFloatStateOf(masterVol.toFloat()) }
    var masterDragging by remember { mutableStateOf(false) }
    var masterTouchMs by remember { mutableLongStateOf(0L) }
    var masterSentMs by remember { mutableLongStateOf(0L) }

    LaunchedEffect(masterVol) {
        if (!masterDragging && System.currentTimeMillis() - masterTouchMs > 500L) {
            masterSlider = masterVol.toFloat()
        }
    }

    LaunchedEffect(connected) {
        if (connected) {
            client.requestAudioSessions()
        }
    }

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
            Column(Modifier.weight(1f)) {
                Text("Per-App Audio Mixer", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                Text("Windows Core Audio master & per-app sliders", fontSize = 12.sp, color = OneColors.TextSecondary)
            }
            FilledTonalIconButton(
                onClick = { if (connected) client.requestAudioSessions() },
                enabled = connected,
                modifier = Modifier.size(44.dp)
            ) {
                Icon(Icons.Outlined.Refresh, contentDescription = "Refresh audio apps", tint = OneColors.Accent)
            }
        }

        TonalCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Master Output", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                    val outName by client.audioOutputName.collectAsState()
                    if (outName.isNotBlank()) {
                        Text(outName, fontSize = 11.5.sp, color = OneColors.Accent, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                FilledTonalButton(
                    onClick = { client.switchAudioOutput() },
                    enabled = connected,
                    shape = CircleShape,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                    modifier = Modifier.height(34.dp)
                ) {
                    Icon(Icons.Outlined.SwapHoriz, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Switch", fontSize = 12.sp)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                IconButton(onClick = { client.pressKey("volume_mute") }, enabled = connected, modifier = Modifier.size(44.dp)) {
                    Icon(
                        if (masterMuted || masterSlider <= 0f) Icons.AutoMirrored.Outlined.VolumeOff else Icons.AutoMirrored.Outlined.VolumeUp,
                        contentDescription = "Mute Master",
                        tint = if (masterMuted) OneColors.Danger else OneColors.Accent
                    )
                }
                Slider(
                    value = masterSlider,
                    onValueChange = { v ->
                        val now = System.currentTimeMillis()
                        masterDragging = true
                        masterTouchMs = now
                        masterSlider = v
                        if (now - masterSentMs >= 55L) {
                            masterSentMs = now
                            client.setVolume(v.roundToInt())
                        }
                    },
                    onValueChangeFinished = {
                        masterDragging = false
                        masterTouchMs = System.currentTimeMillis()
                        client.setVolume(masterSlider.roundToInt())
                    },
                    valueRange = 0f..100f,
                    enabled = connected,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    "${masterSlider.roundToInt()}%",
                    fontSize = 13.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    color = OneColors.TextSecondary,
                    modifier = Modifier.width(40.dp)
                )
            }
        }

        TonalCard {
            Text("Applications (${sessions.size})", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
            if (sessions.isEmpty()) {
                Text(
                    if (connected) "No active app audio sessions found. Play audio on your PC and tap Refresh." else "Connect to PC to view audio apps.",
                    fontSize = 12.5.sp,
                    color = OneColors.TextMuted
                )
            } else {
                sessions.forEachIndexed { idx, app ->
                    key(app.pid, app.name) {
                        if (idx > 0) HorizontalDivider(color = OneColors.BorderSubtle)
                        var appSlider by remember { mutableFloatStateOf(app.volume.toFloat()) }
                        var appDragging by remember { mutableStateOf(false) }
                        var appTouchMs by remember { mutableLongStateOf(0L) }
                        var appSentMs by remember { mutableLongStateOf(0L) }

                        LaunchedEffect(app.volume) {
                            if (!appDragging && System.currentTimeMillis() - appTouchMs > 500L) {
                                appSlider = app.volume.toFloat()
                            }
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(app.name, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = OneColors.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                Text(
                                    if (app.muted) "Muted" else "${appSlider.roundToInt()}%",
                                    fontSize = 12.5.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = if (app.muted) OneColors.Danger else OneColors.Accent
                                )
                            }
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                IconButton(
                                    onClick = { client.setAppMute(app.pid, !app.muted) },
                                    enabled = connected,
                                    modifier = Modifier.size(40.dp)
                                ) {
                                    Icon(
                                        if (app.muted) Icons.AutoMirrored.Outlined.VolumeOff else Icons.AutoMirrored.Outlined.VolumeUp,
                                        contentDescription = "Mute ${app.name}",
                                        tint = if (app.muted) OneColors.Danger else OneColors.TextSecondary,
                                        modifier = Modifier.size(19.dp)
                                    )
                                }
                                Slider(
                                    value = appSlider,
                                    onValueChange = { v ->
                                        val now = System.currentTimeMillis()
                                        appDragging = true
                                        appTouchMs = now
                                        appSlider = v
                                        if (now - appSentMs >= 55L) {
                                            appSentMs = now
                                            client.setAppVolume(app.pid, v.roundToInt())
                                        }
                                    },
                                    onValueChangeFinished = {
                                        appDragging = false
                                        appTouchMs = System.currentTimeMillis()
                                        client.setAppVolume(app.pid, appSlider.roundToInt())
                                    },
                                    valueRange = 0f..100f,
                                    enabled = connected,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun ClipboardAndAlertsScreen(client: OneControllClient) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val connected by client.connected.collectAsState()
    val history by client.clipboardHistory.collectAsState()
    val notifications by client.notifications.collectAsState()

    var imageCache by remember { mutableStateOf<Map<String, Pair<ByteArray, ImageBitmap>>>(emptyMap()) }
    var statusBanner by remember { mutableStateOf<String?>(null) }

    val pickClipImageLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null && connected) {
            scope.launch {
                val ok = client.uploadClipboardImage(uri)
                statusBanner = if (ok) "Sent image to PC clipboard" else "Image upload failed"
            }
        }
    }

    LaunchedEffect(statusBanner) {
        if (statusBanner != null) {
            kotlinx.coroutines.delay(2200)
            statusBanner = null
        }
    }

    LaunchedEffect(connected) {
        if (connected) {
            client.requestClipboardHistory()
            client.requestNotifications()
        }
    }

    // Lazily fetch thumbnails for synced clipboard images
    LaunchedEffect(history, connected) {
        if (!connected) return@LaunchedEffect
        val missing = history.mapNotNull { it.imageId }.filter { it !in imageCache }
        for (imgId in missing.take(8)) {
            val bytes = client.fetchClipboardImageBytes(imgId) ?: continue
            val bmp = withContext(Dispatchers.Default) {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
            } ?: continue
            imageCache = imageCache + (imgId to (bytes to bmp))
        }
    }

    fun copyEntryToPhone(entry: dev.onecontroll.phone.net.ClipboardEntry) {
        if (entry.kind == "image" && entry.imageId != null) {
            scope.launch {
                val cached = imageCache[entry.imageId]?.first
                val bytes = cached ?: client.fetchClipboardImageBytes(entry.imageId)
                if (bytes != null) {
                    val ok = client.copyImageBytesToPhoneClipboard(bytes, entry.imageId)
                    statusBanner = if (ok) "Copied image to phone clipboard" else "Failed copying image"
                }
            }
        } else if (entry.text.isNotBlank()) {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("OneControll", entry.text))
            statusBanner = "Copied text to phone clipboard"
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Clipboard & Notifications", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)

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

        // Clipboard History Bridge (Text + Images, Bidirectional)
        TonalCard {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Clipboard Bridge", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                Text("${history.size} clips", fontSize = 11.5.sp, fontFamily = FontFamily.Monospace, color = OneColors.TextMuted)
            }

            // Row 1: Sync Actions (Pull PC / Push Phone Text or Pic / Send Pic from Gallery)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = { client.requestClipboard() },
                    enabled = connected,
                    modifier = Modifier.weight(1f).height(40.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp)
                ) { Text("Pull PC", fontSize = 12.sp) }
                Button(
                    onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        val clip = cm.primaryClip
                        val item = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)
                        val uri = item?.uri
                        val mime = uri?.let { context.contentResolver.getType(it) } ?: ""
                        if (uri != null && mime.startsWith("image/")) {
                            scope.launch {
                                val ok = client.uploadClipboardImage(uri)
                                statusBanner = if (ok) "Pushed phone image to PC" else "Image push failed"
                            }
                        } else {
                            val text = item?.coerceToText(context)?.toString().orEmpty()
                            if (text.isNotEmpty()) {
                                client.pushClipboard(text)
                                statusBanner = "Pushed phone text to PC"
                            } else {
                                statusBanner = "Phone clipboard is empty"
                            }
                        }
                    },
                    enabled = connected,
                    modifier = Modifier.weight(1.1f).height(40.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = OneColors.Accent, contentColor = OneColors.TextOnAccent)
                ) { Text("Push Phone", fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }
                FilledTonalButton(
                    onClick = { pickClipImageLauncher.launch("image/*") },
                    enabled = connected,
                    modifier = Modifier.weight(1f).height(40.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp)
                ) {
                    Icon(Icons.Outlined.Image, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Send Pic", fontSize = 12.sp)
                }
            }

            // Row 2: Copy Recent vs Whole Clipboard (Phone & PC)
            if (history.isNotEmpty()) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.horizontalScroll(rememberScrollState())
                ) {
                    AssistChip(
                        onClick = { copyEntryToPhone(history.first()) },
                        label = { Text("Copy Recent → Phone", fontSize = 11.5.sp) }
                    )
                    AssistChip(
                        onClick = {
                            val allText = history
                                .filter { it.kind == "text" && it.text.isNotBlank() }
                                .joinToString("\n---\n") { it.text }
                            if (allText.isNotBlank()) {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("OneControll All", allText))
                                statusBanner = "Copied all text clips to phone"
                            }
                        },
                        label = { Text("Copy All → Phone", fontSize = 11.5.sp) }
                    )
                    AssistChip(
                        onClick = {
                            client.copyClipboardToPc("recent")
                            statusBanner = "Copied recent clip to PC"
                        },
                        enabled = connected,
                        label = { Text("Copy Recent → PC", fontSize = 11.5.sp) }
                    )
                    AssistChip(
                        onClick = {
                            client.copyClipboardToPc("all")
                            statusBanner = "Copied all text clips to PC"
                        },
                        enabled = connected,
                        label = { Text("Copy All → PC", fontSize = 11.5.sp) }
                    )
                }
            }

            if (history.isEmpty()) {
                Text(
                    "Synced text & screenshots between your PC and phone will appear here automatically.",
                    fontSize = 12.5.sp,
                    color = OneColors.TextMuted
                )
            } else {
                history.forEachIndexed { idx, entry ->
                    if (idx > 0) HorizontalDivider(color = OneColors.BorderSubtle)
                    Column(
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { copyEntryToPhone(entry) }
                            .padding(vertical = 4.dp)
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(entry.source, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = OneColors.Accent)
                                Text(entry.timestamp, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = OneColors.TextMuted)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                TextButton(
                                    onClick = { copyEntryToPhone(entry) },
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                    modifier = Modifier.height(28.dp)
                                ) { Text("To Phone", fontSize = 11.sp, color = OneColors.Accent) }
                                TextButton(
                                    onClick = {
                                        client.copyClipboardToPc("item", entry.id)
                                        statusBanner = "Copied to PC clipboard"
                                    },
                                    enabled = connected,
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                    modifier = Modifier.height(28.dp)
                                ) { Text("To PC", fontSize = 11.sp, color = OneColors.TextSecondary) }
                            }
                        }

                        if (entry.kind == "image") {
                            val bmp = entry.imageId?.let { imageCache[it]?.second }
                            if (bmp != null) {
                                Image(
                                    bitmap = bmp,
                                    contentDescription = entry.text,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(140.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(OneColors.Canvas)
                                )
                            }
                            Text(entry.text, fontSize = 12.sp, color = OneColors.TextSecondary)
                        } else {
                            Text(entry.text, fontSize = 13.sp, color = OneColors.TextPrimary, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }

        // Notification Bridge
        TonalCard {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Notification Bridge", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                OutlinedButton(
                    onClick = {
                        runCatching {
                            context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                        }
                    },
                    modifier = Modifier.height(36.dp),
                    contentPadding = PaddingValues(horizontal = 10.dp)
                ) { Text("Phone Access", fontSize = 12.sp) }
            }
            Text(
                "Grant Phone Access to forward Android notifications to PC, or push PC alerts via POST /api/notify.",
                fontSize = 12.sp,
                color = OneColors.TextSecondary
            )
            if (notifications.isEmpty()) {
                Text("No bridged notifications yet.", fontSize = 12.5.sp, color = OneColors.TextMuted)
            } else {
                notifications.forEachIndexed { idx, n ->
                    if (idx > 0) HorizontalDivider(color = OneColors.BorderSubtle)
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("${n.source} · ${n.app}", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = OneColors.Accent)
                            Text(n.timestamp, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = OneColors.TextMuted)
                        }
                        Text(n.title, fontSize = 13.5.sp, fontWeight = FontWeight.Medium, color = OneColors.TextPrimary)
                        if (n.body.isNotEmpty()) {
                            Text(n.body, fontSize = 12.sp, color = OneColors.TextSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

data class MacroPadItem(
    val id: String,
    val label: String,
    val subtitle: String,
    val icon: ImageVector,
    val destructive: Boolean = false,
    val isCustomCommand: Boolean = false,
    val commandId: String? = null,
    val onRun: () -> Unit,
)

fun macroIconForCommand(name: String, desc: String = ""): ImageVector {
    val l = "$name $desc".lowercase()
    return when {
        l.contains("lock") -> Icons.Outlined.Lock
        l.contains("sleep") || l.contains("suspend") -> Icons.Outlined.Bedtime
        l.contains("restart") || l.contains("reboot") -> Icons.Outlined.RestartAlt
        l.contains("shut") || l.contains("power") -> Icons.Outlined.PowerSettingsNew
        l.contains("cancel") || l.contains("abort") -> Icons.Outlined.Cancel
        l.contains("chrome") || l.contains("browser") || l.contains("web") -> Icons.Outlined.Language
        l.contains("task") -> Icons.Outlined.Memory
        l.contains("steam") || l.contains("game") -> Icons.Outlined.SportsEsports
        l.contains("music") || l.contains("spotify") -> Icons.Outlined.MusicNote
        l.contains("discord") || l.contains("chat") -> Icons.Outlined.Forum
        l.contains("screen") || l.contains("shot") -> Icons.Outlined.ScreenshotMonitor
        l.contains("terminal") || l.contains("cmd") || l.contains("powershell") -> Icons.Outlined.Terminal
        l.contains("folder") || l.contains("explorer") -> Icons.Outlined.Folder
        else -> Icons.Outlined.Bolt
    }
}

fun buildMacroPadCatalog(
    client: OneControllClient,
    commands: List<RemoteCommand>,
): List<MacroPadItem> {
    val builtins = listOf(
        MacroPadItem("macro:play_pause", "Play / Pause", "Toggle PC media", Icons.Outlined.PlayArrow) {
            client.mediaControl("play_pause")
        },
        MacroPadItem("macro:next", "Next Track", "Skip forward", Icons.Outlined.SkipNext) {
            client.mediaControl("next")
        },
        MacroPadItem("macro:prev", "Prev Track", "Previous media", Icons.Outlined.SkipPrevious) {
            client.mediaControl("prev")
        },
        MacroPadItem("macro:mute", "Mute Audio", "Toggle master mute", Icons.AutoMirrored.Outlined.VolumeOff) {
            client.pressKey("volume_mute")
        },
        MacroPadItem("macro:vol_down", "Vol -", "Lower PC volume", Icons.AutoMirrored.Outlined.VolumeUp) {
            client.pressKey("volume_down")
        },
        MacroPadItem("macro:vol_up", "Vol +", "Raise PC volume", Icons.AutoMirrored.Outlined.VolumeUp) {
            client.pressKey("volume_up")
        },
        MacroPadItem("macro:switch_output", "Switch Output", "Cycle speakers/headset", Icons.Outlined.Headphones) {
            client.switchAudioOutput()
        },
        MacroPadItem("macro:task_view", "Task View", "Win + Tab switcher", Icons.Outlined.ViewCarousel) {
            client.pressKey("win_tab")
        },
        MacroPadItem("macro:screenshot", "Screenshot", "Capture PC screen", Icons.Outlined.ScreenshotMonitor) {
            client.pressKey("print_screen")
        },
    )

    val cmdItems = commands.map { cmd ->
        MacroPadItem(
            id = "cmd:${cmd.id}",
            label = cmd.name,
            subtitle = cmd.description.ifBlank { if (cmd.builtin) "PC Command" else "Custom Command" },
            icon = macroIconForCommand(cmd.name, cmd.description),
            destructive = cmd.destructive,
            isCustomCommand = !cmd.builtin,
            commandId = cmd.id,
            onRun = { client.runCommand(cmd.id) },
        )
    }

    return builtins + cmdItems
}

fun isMacroVisible(prefs: android.content.SharedPreferences, id: String): Boolean {
    val hiddenSet = prefs.getStringSet("macro_hidden_ids", emptySet()) ?: emptySet()
    return id !in hiddenSet
}

@Composable
fun MacroPadDockGrid(
    items: List<MacroPadItem>,
    connected: Boolean,
    columns: Int,
    iconSizePref: String,
    confirmDestructive: Boolean,
    onDeleteCustom: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val haptic = LocalHapticFeedback.current
    var pendingConfirm by remember { mutableStateOf<MacroPadItem?>(null) }

    val tileHeight = when (iconSizePref) {
        "compact" -> 66.dp
        "large" -> 104.dp
        else -> 82.dp
    }
    val iconBoxSize = when (iconSizePref) {
        "compact" -> 26.dp
        "large" -> 44.dp
        else -> 34.dp
    }
    val iconSize = when (iconSizePref) {
        "compact" -> 15.dp
        "large" -> 24.dp
        else -> 19.dp
    }
    val labelSize = when (iconSizePref) {
        "compact" -> 11.5.sp
        "large" -> 13.5.sp
        else -> 12.5.sp
    }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        pendingConfirm?.let { item ->
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = OneColors.DangerBg,
                border = BorderStroke(1.dp, OneColors.DangerBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Run '${item.label}' on PC?",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = OneColors.TextPrimary,
                        modifier = Modifier.weight(1f)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TextButton(onClick = { pendingConfirm = null }) { Text("Cancel", fontSize = 12.sp) }
                        Button(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                item.onRun()
                                pendingConfirm = null
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = OneColors.Danger, contentColor = Color.White),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            modifier = Modifier.height(34.dp)
                        ) { Text("Confirm", fontSize = 12.sp) }
                    }
                }
            }
        }

        items.chunked(columns.coerceIn(2, 6)).forEach { rowItems ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                rowItems.forEach { item ->
                    val borderColor = if (item.destructive) OneColors.DangerBorder else OneColors.BorderSubtle
                    val iconTint = if (item.destructive) OneColors.Danger else OneColors.Accent
                    val iconBg = if (item.destructive) OneColors.DangerBg else OneColors.AccentContainer
                    Surface(
                        onClick = {
                            if (!connected) return@Surface
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            if (item.destructive && confirmDestructive) {
                                pendingConfirm = item
                            } else {
                                item.onRun()
                            }
                        },
                        shape = RoundedCornerShape(14.dp),
                        color = OneColors.Surface,
                        border = BorderStroke(1.dp, borderColor),
                        modifier = Modifier
                            .weight(1f)
                            .height(tileHeight)
                    ) {
                        Box(modifier = Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 8.dp)) {
                            Column(
                                modifier = Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.SpaceBetween,
                                horizontalAlignment = if (columns >= 3) Alignment.CenterHorizontally else Alignment.Start
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(iconBoxSize)
                                        .clip(RoundedCornerShape(9.dp))
                                        .background(iconBg),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(item.icon, contentDescription = item.label, tint = iconTint, modifier = Modifier.size(iconSize))
                                }
                                Text(
                                    text = item.label,
                                    fontSize = labelSize,
                                    fontWeight = FontWeight.SemiBold,
                                    color = OneColors.TextPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (item.isCustomCommand && item.commandId != null && onDeleteCustom != null) {
                                IconButton(
                                    onClick = { onDeleteCustom(item.commandId) },
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .size(24.dp)
                                ) {
                                    Icon(Icons.Outlined.Close, contentDescription = "Delete command", tint = OneColors.TextMuted, modifier = Modifier.size(14.dp))
                                }
                            }
                        }
                    }
                }
                repeat(columns.coerceIn(2, 6) - rowItems.size) {
                    Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
fun MacroPadScreen(
    client: OneControllClient,
    fullscreen: Boolean = false,
    onToggleFullscreen: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("onecontroll_prefs", Context.MODE_PRIVATE) }
    val connected by client.connected.collectAsState()
    val commands by client.commands.collectAsState()
    val audioOutputName by client.audioOutputName.collectAsState()

    var iconSizePref by remember { mutableStateOf(prefs.getString("macro_icon_size", "medium") ?: "medium") }
    var dockColumns by remember { mutableIntStateOf(prefs.getInt("macro_dock_columns", 4)) }
    var confirmDestructive by remember { mutableStateOf(prefs.getBoolean("macro_confirm_destructive", true)) }
    var hiddenIds by remember { mutableStateOf(prefs.getStringSet("macro_hidden_ids", emptySet()) ?: emptySet()) }

    DisposableEffect(prefs) {
        val l = android.content.SharedPreferences.OnSharedPreferenceChangeListener { p, _ ->
            iconSizePref = p.getString("macro_icon_size", "medium") ?: "medium"
            dockColumns = p.getInt("macro_dock_columns", 4)
            confirmDestructive = p.getBoolean("macro_confirm_destructive", true)
            hiddenIds = p.getStringSet("macro_hidden_ids", emptySet()) ?: emptySet()
        }
        prefs.registerOnSharedPreferenceChangeListener(l)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(l) }
    }

    LaunchedEffect(connected) {
        if (connected) client.requestCommands()
    }

    val allItems = remember(commands, connected) { buildMacroPadCatalog(client, commands) }
    val visibleItems = remember(allItems, hiddenIds) { allItems.filter { it.id !in hiddenIds } }

    BackHandler(enabled = fullscreen) {
        onToggleFullscreen(false)
    }

    DisposableEffect(fullscreen) {
        val activity = context as? Activity
        if (fullscreen && activity != null) {
            activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        }
        onDispose {
            if (fullscreen && activity != null) {
                activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
                controller.show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    if (fullscreen) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(OneColors.Canvas)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(if (connected) OneColors.Success else OneColors.Warning)
                    )
                    Text("Macro Pad Dock", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                    Surface(
                        shape = CircleShape,
                        color = OneColors.Surface,
                        border = BorderStroke(1.dp, OneColors.BorderSubtle)
                    ) {
                        Text(
                            "${visibleItems.size} actions",
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = OneColors.TextSecondary,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (connected) {
                        Surface(
                            onClick = { client.switchAudioOutput() },
                            shape = CircleShape,
                            color = OneColors.Surface,
                            border = BorderStroke(1.dp, OneColors.BorderSubtle)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                Icon(Icons.Outlined.Headphones, contentDescription = null, tint = OneColors.Accent, modifier = Modifier.size(14.dp))
                                Text(
                                    audioOutputName.ifBlank { "Switch Output" }.take(20),
                                    fontSize = 11.5.sp,
                                    color = OneColors.TextSecondary,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                    FilledTonalButton(
                        onClick = { onToggleFullscreen(false) },
                        shape = CircleShape,
                        modifier = Modifier.height(34.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp)
                    ) {
                        Icon(Icons.Outlined.FullscreenExit, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Exit", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                MacroPadDockGrid(
                    items = visibleItems,
                    connected = connected,
                    columns = dockColumns,
                    iconSizePref = iconSizePref,
                    confirmDestructive = confirmDestructive,
                )
            }
        }
        return
    }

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
            Column(Modifier.weight(1f)) {
                Text("Macro Pad", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
                Text(
                    if (connected) "${visibleItems.size} macros & PC commands" else "Connect to PC to run macros",
                    fontSize = 12.sp,
                    color = OneColors.TextSecondary
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                FilledTonalIconButton(
                    onClick = { if (connected) client.requestCommands() },
                    enabled = connected,
                    modifier = Modifier.size(40.dp)
                ) {
                    Icon(Icons.Outlined.Refresh, contentDescription = "Sync commands", tint = OneColors.Accent, modifier = Modifier.size(18.dp))
                }
                FilledTonalButton(
                    onClick = { showAddForm = !showAddForm },
                    enabled = connected,
                    shape = CircleShape,
                    modifier = Modifier.height(40.dp),
                    contentPadding = PaddingValues(horizontal = 11.dp)
                ) {
                    Icon(if (showAddForm) Icons.Outlined.Close else Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(3.dp))
                    Text(if (showAddForm) "Close" else "New", fontSize = 12.sp)
                }
                Button(
                    onClick = { onToggleFullscreen(true) },
                    shape = CircleShape,
                    modifier = Modifier.height(40.dp),
                    contentPadding = PaddingValues(horizontal = 13.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = OneColors.Accent, contentColor = OneColors.TextOnAccent)
                ) {
                    Icon(Icons.Outlined.Fullscreen, contentDescription = null, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Dock", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }

        if (showAddForm) {
            TonalCard {
                Text("Create Custom PC Command", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = OneColors.TextPrimary)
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
                    Text("Save Command", fontWeight = FontWeight.SemiBold)
                }
            }
        }

        MacroPadDockGrid(
            items = visibleItems,
            connected = connected,
            columns = 2,
            iconSizePref = iconSizePref,
            confirmDestructive = confirmDestructive,
            onDeleteCustom = { id -> client.deleteCommand(id) }
        )
    }
}
