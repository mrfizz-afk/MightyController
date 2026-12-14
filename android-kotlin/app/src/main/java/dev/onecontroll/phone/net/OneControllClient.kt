package dev.onecontroll.phone.net

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.BufferedSink
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

const val BIN_SCREEN_JPEG: Byte = 0x01
const val BIN_CAMERA_JPEG: Byte = 0x02
const val BIN_MIC_PCM16: Byte = 0x03
const val BIN_PHONE_SCREEN_JPEG: Byte = 0x04
const val BIN_GAMEPAD_STATE: Byte = 0x05
const val BIN_GAMEPAD_RUMBLE: Byte = 0x06

data class DiscoveredPc(val pcName: String, val ip: String, val port: Int)
data class SavedPc(val pcName: String, val ip: String, val port: Int, val token: String, val mac: String = "")
data class AppAudioSession(val pid: Int, val name: String, val volume: Int, val muted: Boolean)
data class RemoteProcess(val pid: Int, val name: String, val cpuPercent: Float, val memoryMb: Int)
data class AiCodingSession(
    val id: String,
    val tool: String,
    val title: String,
    val model: String,
    val status: String,
    val detail: String,
    val updatedAgo: String,
)
data class AiApprovalRequest(
    val id: String,
    val tool: String,
    val title: String,
    val detail: String,
    val createdAt: String,
)
data class AiModelOption(
    val id: String,
    val label: String,
    val tool: String,
)
data class AiChatTurn(
    val role: String,
    val text: String,
    val summary: String = "",
    val attachments: List<String> = emptyList(),
    val durationMs: Long = 0L,
    val timestamp: String = "",
)
data class AiPromptResult(
    val id: String,
    val tool: String,
    val model: String,
    val effort: String,
    val prompt: String,
    val status: String,
    val summary: String,
    val rawOutput: String,
    val durationMs: Long,
    val createdAt: String,
    val storedAt: String = "",
    val attachments: List<String> = emptyList(),
    val conversationId: String? = null,
    val turns: List<AiChatTurn> = emptyList(),
)
data class ClipboardEntry(
    val id: String = "",
    val kind: String = "text",
    val text: String,
    val imageId: String? = null,
    val source: String,
    val timestamp: String,
)
data class PcDrive(
    val mount: String,
    val label: String,
    val fsType: String,
    val freeBytes: Long,
    val totalBytes: Long,
)
data class PcShortcut(val name: String, val path: String)
data class PcFsEntry(
    val name: String,
    val path: String,
    val isDir: Boolean,
    val sizeBytes: Long,
    val modifiedMs: Long,
    val ext: String,
    val kind: String,
)
data class NotificationItem(
    val id: String,
    val source: String,
    val app: String,
    val title: String,
    val body: String,
    val timestamp: String,
)
data class RemoteCommand(
    val id: String,
    val name: String,
    val description: String,
    val destructive: Boolean,
    val builtin: Boolean = true,
)
data class RemoteFile(val name: String, val sizeBytes: Long)
data class RemoteWindow(val hwnd: Long, val title: String, val onDesktop2: Boolean)
data class Desktop2State(
    val driverInstalled: Boolean = false,
    val virtualActive: Boolean = false,
    val monitorCount: Int = 1,
    val isolatedInput: Boolean = true,
)
data class TransferProgress(val filename: String, val direction: String, val progress: Float, val active: Boolean)
data class DiskStatItem(
    val mount: String,
    val name: String,
    val usedGb: Float,
    val totalGb: Float,
    val percent: Float,
)

data class BatterySamplePoint(
    val ts: Long,
    val pct: Int,
    val charging: Boolean,
)

data class ChargeSessionRecord(
    val startTs: Long,
    val endTs: Long,
    val startPct: Int,
    val endPct: Int,
    val durationMin: Int,
    val completed: Boolean,
)

data class WirelessAlertSettings(
    val defaultThreshold: Int = 20,
    val warn10And5: Boolean = true,
    val notifyFull: Boolean = true,
)

data class WirelessBattery(
    val key: String = "",
    val name: String,
    val rawName: String = name,
    val kind: String,
    val via: String = "BT",
    val brand: String = "",
    val brandColor: String = "",
    val percent: Int,
    val charging: Boolean,
    val full: Boolean = false,
    val asleep: Boolean = false,
    val connected: Boolean = true,
    val detail: String = "",
    val millivolts: Int = 0,
    val healthPercent: Int? = null,
    val drainPerHour: Float? = null,
    val estHoursLeft: Float? = null,
    val estFullHours: Float? = null,
    val badge: String = "",
    val hidden: Boolean = false,
    val alertThreshold: Int = -1,
    val history24h: List<BatterySamplePoint> = emptyList(),
    val history7d: List<BatterySamplePoint> = emptyList(),
    val history30d: List<BatterySamplePoint> = emptyList(),
    val chargeSessions: List<ChargeSessionRecord> = emptyList(),
)

data class RemoteAiTracker(
    val id: String,
    val name: String,
    val provider: String,
    val remaining: Float,
    val total: Float,
    val unit: String,
    val live: Boolean,
    val updatedAtMs: Long,
    val status: String,
    val error: String?,
)

data class NowPlayingInfo(
    val title: String,
    val artist: String,
    val appName: String,
    val isPlaying: Boolean,
)

data class SystemStats(
    val cpuName: String = "CPU",
    val cpuPercent: Float = 0f,
    val cpuTempC: Float? = null,
    val ramUsedGb: Float = 0f,
    val ramTotalGb: Float = 0f,
    val ramPercent: Float = 0f,
    val gpuName: String = "GPU",
    val gpuPercent: Float = 0f,
    val vramUsedMb: Int = 0,
    val vramTotalMb: Int = 0,
    val vramPercent: Float = 0f,
    val gpuTempC: Float? = null,
    val diskUsedGb: Float = 0f,
    val diskTotalGb: Float = 0f,
    val diskPercent: Float = 0f,
    val disks: List<DiskStatItem> = emptyList(),
    val netDownKbps: Float = 0f,
    val netUpKbps: Float = 0f,
    val pingMs: Float? = null,
    val uptimeSecs: Long = 0L,
    val wirelessBatteries: List<WirelessBattery> = emptyList(),
    val wirelessAlertSettings: WirelessAlertSettings = WirelessAlertSettings(),
    val wirelessBackend: String = "Native",
    val nowPlaying: NowPlayingInfo? = null,
    val audioOutputName: String = "",
)

class OneControllClient(private val context: Context) {
    private val prefs = context.getSharedPreferences("onecontroll_prefs", Context.MODE_PRIVATE)

    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .writeTimeout(0, TimeUnit.SECONDS)
        .pingInterval(30, TimeUnit.SECONDS)
        .build()

    private var ws: WebSocket? = null
    private var currentIp: String = ""
    private var currentPort: Int = 7878
    private var currentToken: String = ""

    private val _connected = MutableStateFlow(false)
    val connected = _connected.asStateFlow()

    private val _pcName = MutableStateFlow("")
    val pcName = _pcName.asStateFlow()

    private val _savedPcs = MutableStateFlow<List<SavedPc>>(loadSavedPcs())
    val savedPcs = _savedPcs.asStateFlow()

    private val _screenFrame = MutableStateFlow<Bitmap?>(null)
    val screenFrame = _screenFrame.asStateFlow()

    private val _audioOutputName = MutableStateFlow("")
    val audioOutputName = _audioOutputName.asStateFlow()

    private val _themeSyncEvents = MutableSharedFlow<Triple<String, String, Boolean>>(extraBufferCapacity = 8)
    val themeSyncEvents = _themeSyncEvents.asSharedFlow()

    // Dedicated latest-frame-only decoder with 2-slot double-buffered mutable RGB_565 Bitmap reuse
    // (eliminates ~800 KB-1.8 MB per-frame GC allocations while keeping Compose thread-safe!)
    private val pendingScreenBytes = AtomicReference<ByteArray?>(null)
    private val decodeScheduled = AtomicBoolean(false)
    private val decodeExecutor = Executors.newSingleThreadExecutor()
    private val bitmapPool = arrayOfNulls<Bitmap>(2)
    private var bitmapPoolSlot = 0

    private fun decodeScreenFrame(buf: ByteArray): Bitmap? {
        val slot = bitmapPoolSlot
        bitmapPoolSlot = (bitmapPoolSlot + 1) and 1
        val reusable = bitmapPool[slot]
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.RGB_565
            inMutable = true
            if (reusable != null && !reusable.isRecycled) {
                inBitmap = reusable
            }
        }
        val decoded = try {
            BitmapFactory.decodeByteArray(buf, 1, buf.size - 1, opts)
        } catch (_: IllegalArgumentException) {
            // Resolution changed; allocate fresh mutable bitmap for this slot
            val freshOpts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.RGB_565
                inMutable = true
            }
            BitmapFactory.decodeByteArray(buf, 1, buf.size - 1, freshOpts)
        }
        if (decoded != null) {
            bitmapPool[slot] = decoded
        }
        return decoded
    }

    private val _streaming = MutableStateFlow(false)
    val streaming = _streaming.asStateFlow()

    private val _streamFps = MutableStateFlow(0)
    val streamFps = _streamFps.asStateFlow()
    private var fpsWindowStartMs: Long = 0L
    private var fpsFrameCounter: Int = 0

    private var lastMonitorIndex: Int = 0

    private val _monitorCount = MutableStateFlow(1)
    val monitorCount = _monitorCount.asStateFlow()

    private val _desktop2State = MutableStateFlow(Desktop2State())
    val desktop2State = _desktop2State.asStateFlow()

    private val _remoteWindows = MutableStateFlow<List<RemoteWindow>>(emptyList())
    val remoteWindows = _remoteWindows.asStateFlow()

    private val _commands = MutableStateFlow<List<RemoteCommand>>(emptyList())
    val commands = _commands.asStateFlow()

    private val _remoteFiles = MutableStateFlow<List<RemoteFile>>(emptyList())
    val remoteFiles = _remoteFiles.asStateFlow()

    private val _transfer = MutableStateFlow<TransferProgress?>(null)
    val transfer = _transfer.asStateFlow()

    private val _systemStats = MutableStateFlow(SystemStats())
    val systemStats = _systemStats.asStateFlow()

    private val _remoteAiTrackers = MutableStateFlow<List<RemoteAiTracker>>(emptyList())
    val remoteAiTrackers = _remoteAiTrackers.asStateFlow()

    private val _audioSessions = MutableStateFlow<List<AppAudioSession>>(emptyList())
    val audioSessions = _audioSessions.asStateFlow()

    private val _processes = MutableStateFlow<List<RemoteProcess>>(emptyList())
    val processes = _processes.asStateFlow()

    private val _aiCodingSessions = MutableStateFlow<List<AiCodingSession>>(emptyList())
    val aiCodingSessions = _aiCodingSessions.asStateFlow()

    private val _aiApprovals = MutableStateFlow<List<AiApprovalRequest>>(emptyList())
    val aiApprovals = _aiApprovals.asStateFlow()

    private val _aiPromptResults = MutableStateFlow<List<AiPromptResult>>(emptyList())
    val aiPromptResults = _aiPromptResults.asStateFlow()

    private val _aiHooksStatus = MutableStateFlow("Not checked yet")
    val aiHooksStatus = _aiHooksStatus.asStateFlow()

    private val _aiAvailableModels = MutableStateFlow<List<AiModelOption>>(emptyList())
    val aiAvailableModels = _aiAvailableModels.asStateFlow()

    private val notifiedApprovalIds = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val notifiedPromptIds = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    @Volatile
    var onNewAiApproval: ((AiApprovalRequest) -> Unit)? = null
    @Volatile
    var onAiPromptFinished: ((AiPromptResult) -> Unit)? = null

    private val _clipboardHistory = MutableStateFlow<List<ClipboardEntry>>(emptyList())
    val clipboardHistory = _clipboardHistory.asStateFlow()

    private val _notifications = MutableStateFlow<List<NotificationItem>>(emptyList())
    val notifications = _notifications.asStateFlow()

    private val _usbConnected = MutableStateFlow(false)
    val usbConnected = _usbConnected.asStateFlow()

    private val _transportMode = MutableStateFlow("Wi-Fi")
    val transportMode = _transportMode.asStateFlow()

    private val _volumeLevel = MutableStateFlow(50)
    val volumeLevel = _volumeLevel.asStateFlow()

    private val _volumeMuted = MutableStateFlow(false)
    val volumeMuted = _volumeMuted.asStateFlow()

    private val _toasts = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val toasts = _toasts.asSharedFlow()

    private val _clipboardFromPc = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val clipboardFromPc = _clipboardFromPc.asSharedFlow()

    data class RemoteMirrorConfig(val enabled: Boolean, val maxHeight: Int = 720, val fps: Int = 30)
    private val _remoteMirrorRequest = MutableSharedFlow<RemoteMirrorConfig>(extraBufferCapacity = 4)
    val remoteMirrorRequest = _remoteMirrorRequest.asSharedFlow()

    private val _gamepadRumble = MutableSharedFlow<Pair<Int, Int>>(extraBufferCapacity = 16)
    val gamepadRumble = _gamepadRumble.asSharedFlow()

    private fun loadSavedPcs(): List<SavedPc> {
        val raw = prefs.getString("saved_pcs", "[]") ?: "[]"
        val out = mutableListOf<SavedPc>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    SavedPc(
                        pcName = o.optString("pc_name", "Windows PC"),
                        ip = o.getString("ip"),
                        port = o.optInt("port", 7878),
                        token = o.getString("token"),
                        mac = o.optString("mac", ""),
                    )
                )
            }
        }
        return out
    }

    private fun persistSavedPcs(list: List<SavedPc>) {
        val arr = JSONArray()
        list.forEach { pc ->
            arr.put(
                JSONObject()
                    .put("pc_name", pc.pcName)
                    .put("ip", pc.ip)
                    .put("port", pc.port)
                    .put("token", pc.token)
                    .put("mac", pc.mac)
            )
        }
        prefs.edit().putString("saved_pcs", arr.toString()).apply()
        _savedPcs.value = list
    }

    fun removeSavedPc(token: String) {
        persistSavedPcs(_savedPcs.value.filterNot { it.token == token })
    }

    suspend fun discoverPcs(): List<DiscoveredPc> = withContext(Dispatchers.IO) {
        val found = mutableListOf<DiscoveredPc>()
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket().apply {
                broadcast = true
                soTimeout = 350
            }
            val msg = "ONECONTROLL_DISCOVER".toByteArray()
            val targets = listOf("255.255.255.255", "10.0.2.2")
            for (host in targets) {
                runCatching {
                    val addr = InetAddress.getByName(host)
                    socket.send(DatagramPacket(msg, msg.size, addr, 7879))
                }
            }

            val buf = ByteArray(512)
            val deadline = System.currentTimeMillis() + 900
            while (System.currentTimeMillis() < deadline) {
                try {
                    val pkt = DatagramPacket(buf, buf.size)
                    socket.receive(pkt)
                    val json = JSONObject(String(pkt.data, 0, pkt.length))
                    if (json.optString("service") == "onecontroll") {
                        val pc = DiscoveredPc(
                            pcName = json.optString("pc_name", "Windows PC"),
                            ip = json.optString("ip", pkt.address.hostAddress ?: ""),
                            port = json.optInt("port", 7878),
                        )
                        if (found.none { it.ip == pc.ip && it.port == pc.port }) {
                            found.add(pc)
                        }
                    }
                } catch (_: Exception) {
                    // timeout tick
                }
            }
        } catch (_: Exception) {
        } finally {
            socket?.close()
        }
        found
    }

    suspend fun pairAndConnect(ip: String, port: Int, pin: String, deviceName: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            try {
                val body = JSONObject()
                    .put("device_name", deviceName.ifBlank { Build.MODEL })
                    .put("pin", pin.filter { it.isDigit() })
                    .toString()
                    .toRequestBody("application/json".toMediaType())

                val req = Request.Builder()
                    .url("http://${ip.trim()}:$port/api/pair")
                    .post(body)
                    .build()

                http.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        return@withContext Result.failure(Exception(text.ifBlank { "Pairing failed (${resp.code})" }))
                    }
                    val json = JSONObject(text)
                    val token = json.getString("token")
                    val pcName = json.optString("pc_name", "Windows PC")

                    val updated = listOf(SavedPc(pcName, ip.trim(), port, token)) +
                        _savedPcs.value.filterNot { it.ip == ip.trim() && it.port == port }
                    persistSavedPcs(updated)
                    connect(ip.trim(), port, token, pcName)
                    Result.success(Unit)
                }
            } catch (e: Exception) {
                Result.failure(Exception("Could not reach PC: ${e.message}"))
            }
        }

    fun connect(ip: String, port: Int, token: String, fallbackName: String) {
        disconnect()
        currentIp = ip
        currentPort = port
        currentToken = token
        _transportMode.value = if (ip == "127.0.0.1" || ip == "localhost") "USB" else if (ip.startsWith("100.")) "Tailscale" else "Wi-Fi"

        val req = Request.Builder()
            .url("ws://$ip:$port/ws?token=$token")
            .build()

        ws = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                _connected.value = true
                _pcName.value = fallbackName
                _toasts.tryEmit("Connected to $fallbackName")
                sendJson(JSONObject().put("type", "request_commands"))
                sendJson(JSONObject().put("type", "request_volume"))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching {
                    val json = JSONObject(text)
                    when (json.optString("type")) {
                        "welcome" -> {
                            _pcName.value = json.optString("pc_name", fallbackName)
                            _streaming.value = json.optBoolean("screen_share_active", false)
                            _monitorCount.value = json.optInt("monitor_count", 1).coerceAtLeast(1)
                            sendPhoneMirrorCaps(dev.onecontroll.phone.service.OneControllAccessibilityService.instance != null)
                        }
                        "commands" -> {
                            val arr = json.optJSONArray("commands") ?: JSONArray()
                            val list = mutableListOf<RemoteCommand>()
                            for (i in 0 until arr.length()) {
                                val c = arr.getJSONObject(i)
                                list.add(
                                    RemoteCommand(
                                        id = c.getString("id"),
                                        name = c.getString("name"),
                                        description = c.optString("description", ""),
                                        destructive = c.optBoolean("destructive", false),
                                        builtin = c.optBoolean("builtin", true),
                                    )
                                )
                            }
                            _commands.value = list
                        }
                        "command_result" -> {
                            _toasts.tryEmit(json.optString("message", "Command executed"))
                        }
                        "volume" -> {
                            _volumeLevel.value = json.optInt("level", 50).coerceIn(0, 100)
                            _volumeMuted.value = json.optBoolean("muted", false)
                        }
                        "desktop2_status" -> {
                            val count = json.optInt("monitor_count", 1).coerceAtLeast(1)
                            _monitorCount.value = count
                            _desktop2State.value = Desktop2State(
                                driverInstalled = json.optBoolean("driver_installed", false),
                                virtualActive = json.optBoolean("virtual_active", false),
                                monitorCount = count,
                                isolatedInput = json.optBoolean("isolated_input", true),
                            )
                        }
                        "set_phone_mirror" -> {
                            _remoteMirrorRequest.tryEmit(
                                RemoteMirrorConfig(
                                    enabled = json.optBoolean("enabled", false),
                                    maxHeight = json.optInt("max_height", 720),
                                    fps = json.optInt("fps", 30),
                                )
                            )
                        }
                        "phone_input" -> {
                            val svc = dev.onecontroll.phone.service.OneControllAccessibilityService.instance
                            if (svc != null) {
                                when (json.optString("kind")) {
                                    "tap" -> svc.tapNormalized(
                                        json.optDouble("nx", 0.5).toFloat(),
                                        json.optDouble("ny", 0.5).toFloat()
                                    )
                                    "swipe" -> svc.swipeNormalized(
                                        json.optDouble("nx", 0.5).toFloat(),
                                        json.optDouble("ny", 0.5).toFloat(),
                                        json.optDouble("nx2", 0.5).toFloat(),
                                        json.optDouble("ny2", 0.5).toFloat(),
                                        json.optLong("duration_ms", 160L)
                                    )
                                    "key" -> svc.performKey(json.optInt("keycode", 0))
                                }
                            }
                        }
                        "windows" -> {
                            val arr = json.optJSONArray("windows") ?: JSONArray()
                            val list = mutableListOf<RemoteWindow>()
                            for (i in 0 until arr.length()) {
                                val w = arr.getJSONObject(i)
                                list.add(
                                    RemoteWindow(
                                        hwnd = w.optLong("hwnd", 0L),
                                        title = w.optString("title", ""),
                                        onDesktop2 = w.optBoolean("on_desktop2", false),
                                    )
                                )
                            }
                            _remoteWindows.value = list
                        }
                        "clipboard" -> {
                            val clip = json.optString("text", "")
                            _clipboardFromPc.tryEmit(clip)
                            _toasts.tryEmit("Copied PC clipboard")
                        }
                        "error" -> {
                            _toasts.tryEmit(json.optString("message", "PC error"))
                        }
                        "ai_trackers" -> {
                            val arr = json.optJSONArray("trackers") ?: JSONArray()
                            val list = mutableListOf<RemoteAiTracker>()
                            for (i in 0 until arr.length()) {
                                val t = arr.getJSONObject(i)
                                list.add(
                                    RemoteAiTracker(
                                        id = t.optString("id", "ai-$i"),
                                        name = t.optString("name", "AI Tracker"),
                                        provider = t.optString("provider", "custom"),
                                        remaining = t.optDouble("remaining", 0.0).toFloat(),
                                        total = t.optDouble("total", 100.0).toFloat().coerceAtLeast(1f),
                                        unit = t.optString("unit", "credits"),
                                        live = t.optBoolean("live", false),
                                        updatedAtMs = t.optLong("updated_at_ms", 0L),
                                        status = t.optString("status", ""),
                                        error = if (t.isNull("error")) null else t.optString("error"),
                                    )
                                )
                            }
                            _remoteAiTrackers.value = list
                        }
                        "audio_sessions" -> {
                            val arr = json.optJSONArray("sessions") ?: JSONArray()
                            _audioSessions.value = List(arr.length()) { i ->
                                val s = arr.getJSONObject(i)
                                AppAudioSession(
                                    pid = s.optInt("pid", 0),
                                    name = s.optString("name", "App"),
                                    volume = s.optInt("volume", 100),
                                    muted = s.optBoolean("muted", false),
                                )
                            }
                        }
                        "processes" -> {
                            val arr = json.optJSONArray("processes") ?: JSONArray()
                            _processes.value = List(arr.length()) { i ->
                                val p = arr.getJSONObject(i)
                                RemoteProcess(
                                    pid = p.optInt("pid", 0),
                                    name = p.optString("name", "proc"),
                                    cpuPercent = p.optDouble("cpu_percent", 0.0).toFloat(),
                                    memoryMb = p.optInt("memory_mb", 0),
                                )
                            }
                        }
                        "ai_coding" -> {
                            val sArr = json.optJSONArray("sessions") ?: JSONArray()
                            _aiCodingSessions.value = List(sArr.length()) { i ->
                                val s = sArr.getJSONObject(i)
                                AiCodingSession(
                                    id = s.optString("id", "s-$i"),
                                    tool = s.optString("tool", "AI"),
                                    title = s.optString("title", ""),
                                    model = s.optString("model", ""),
                                    status = s.optString("status", "recent"),
                                    detail = s.optString("detail", ""),
                                    updatedAgo = s.optString("updated_ago", ""),
                                )
                            }
                            val aArr = json.optJSONArray("approvals") ?: JSONArray()
                            val newApprovals = List(aArr.length()) { i ->
                                val a = aArr.getJSONObject(i)
                                AiApprovalRequest(
                                    id = a.optString("id", "a-$i"),
                                    tool = a.optString("tool", "AI Agent"),
                                    title = a.optString("title", ""),
                                    detail = a.optString("detail", ""),
                                    createdAt = a.optString("created_at", ""),
                                )
                            }
                            _aiApprovals.value = newApprovals
                            newApprovals.forEach { apr ->
                                if (notifiedApprovalIds.add(apr.id)) {
                                    onNewAiApproval?.invoke(apr)
                                }
                            }

                            val pArr = json.optJSONArray("prompts") ?: JSONArray()
                            val newPrompts = List(pArr.length()) { i ->
                                val p = pArr.getJSONObject(i)
                                val attArr = p.optJSONArray("attachments")
                                val atts = if (attArr != null) {
                                    List(attArr.length()) { j -> attArr.optString(j, "") }.filter { it.isNotBlank() }
                                } else emptyList()
                                val turnsArr = p.optJSONArray("turns")
                                val turns = if (turnsArr != null) {
                                    List(turnsArr.length()) { j ->
                                        val t = turnsArr.getJSONObject(j)
                                        val tAtt = t.optJSONArray("attachments")
                                        val tAtts = if (tAtt != null) {
                                            List(tAtt.length()) { k -> tAtt.optString(k, "") }.filter { it.isNotBlank() }
                                        } else emptyList()
                                        AiChatTurn(
                                            role = t.optString("role", "assistant"),
                                            text = t.optString("text", ""),
                                            summary = t.optString("summary", ""),
                                            attachments = tAtts,
                                            durationMs = t.optLong("duration_ms", 0L),
                                            timestamp = t.optString("timestamp", ""),
                                        )
                                    }
                                } else emptyList()
                                AiPromptResult(
                                    id = p.optString("id", "p-$i"),
                                    tool = p.optString("tool", "AI"),
                                    model = p.optString("model", ""),
                                    effort = p.optString("effort", ""),
                                    prompt = p.optString("prompt", ""),
                                    status = p.optString("status", "done"),
                                    summary = p.optString("summary", ""),
                                    rawOutput = p.optString("raw_output", ""),
                                    durationMs = p.optLong("duration_ms", 0L),
                                    createdAt = p.optString("created_at", ""),
                                    storedAt = p.optString("stored_at", ""),
                                    attachments = atts,
                                    conversationId = if (p.isNull("conversation_id")) null else p.optString("conversation_id", "").takeIf { it.isNotBlank() },
                                    turns = turns,
                                )
                            }
                            _aiPromptResults.value = newPrompts
                            newPrompts.forEach { pr ->
                                if ((pr.status == "done" || pr.status == "error") && notifiedPromptIds.add(pr.id)) {
                                    onAiPromptFinished?.invoke(pr)
                                }
                            }

                            val hs = json.optString("hooks_status", "")
                            if (hs.isNotBlank()) _aiHooksStatus.value = hs

                            val mArr = json.optJSONArray("available_models")
                            if (mArr != null) {
                                _aiAvailableModels.value = List(mArr.length()) { i ->
                                    val m = mArr.getJSONObject(i)
                                    AiModelOption(
                                        id = m.optString("id", ""),
                                        label = m.optString("label", ""),
                                        tool = m.optString("tool", ""),
                                    )
                                }.filter { it.id.isNotBlank() && it.label.isNotBlank() }
                            }
                        }
                        "clipboard_history" -> {
                            val arr = json.optJSONArray("items") ?: JSONArray()
                            _clipboardHistory.value = List(arr.length()) { i ->
                                val c = arr.getJSONObject(i)
                                ClipboardEntry(
                                    id = c.optString("id", "clip-$i"),
                                    kind = c.optString("kind", "text"),
                                    text = c.optString("text", ""),
                                    imageId = c.optString("image_id", "").takeIf { it.isNotBlank() },
                                    source = c.optString("source", "PC"),
                                    timestamp = c.optString("timestamp", ""),
                                )
                            }
                        }
                        "notifications" -> {
                            val arr = json.optJSONArray("items") ?: JSONArray()
                            _notifications.value = List(arr.length()) { i ->
                                val n = arr.getJSONObject(i)
                                NotificationItem(
                                    id = n.optString("id", "n-$i"),
                                    source = n.optString("source", "PC"),
                                    app = n.optString("app", "App"),
                                    title = n.optString("title", ""),
                                    body = n.optString("body", ""),
                                    timestamp = n.optString("timestamp", ""),
                                )
                            }
                        }
                        "usb_status" -> {
                            _usbConnected.value = json.optBoolean("connected", false)
                        }
                        "system_stats" -> {
                            val diskList = mutableListOf<DiskStatItem>()
                            val dArr = json.optJSONArray("disks")
                            if (dArr != null) {
                                for (i in 0 until dArr.length()) {
                                    val d = dArr.getJSONObject(i)
                                    diskList.add(
                                        DiskStatItem(
                                            mount = d.optString("mount", ""),
                                            name = d.optString("name", "Disk"),
                                            usedGb = d.optDouble("used_gb", 0.0).toFloat(),
                                            totalGb = d.optDouble("total_gb", 0.0).toFloat(),
                                            percent = d.optDouble("percent", 0.0).toFloat(),
                                        )
                                    )
                                }
                            }
                            val battList = mutableListOf<WirelessBattery>()
                            val battArr = json.optJSONArray("wireless_batteries")
                            fun parseSamples(arr: JSONArray?): List<BatterySamplePoint> {
                                if (arr == null) return emptyList()
                                return List(arr.length()) { idx ->
                                    val s = arr.getJSONObject(idx)
                                    BatterySamplePoint(
                                        ts = s.optLong("ts", 0L),
                                        pct = s.optInt("pct", 0).coerceIn(0, 100),
                                        charging = s.optBoolean("charging", false),
                                    )
                                }
                            }
                            if (battArr != null) {
                                for (i in 0 until battArr.length()) {
                                    val b = battArr.optJSONObject(i) ?: continue
                                    val sessArr = b.optJSONArray("charge_sessions")
                                    val sessions = if (sessArr != null) {
                                        List(sessArr.length()) { j ->
                                            val cs = sessArr.getJSONObject(j)
                                            ChargeSessionRecord(
                                                startTs = cs.optLong("start_ts", 0L),
                                                endTs = cs.optLong("end_ts", 0L),
                                                startPct = cs.optInt("start_pct", 0),
                                                endPct = cs.optInt("end_pct", 0),
                                                durationMin = cs.optInt("duration_min", 0),
                                                completed = cs.optBoolean("completed", false),
                                            )
                                        }
                                    } else emptyList()
                                    val name = b.optString("name", "Device")
                                    battList.add(
                                        WirelessBattery(
                                            key = b.optString("key", "dev-$i"),
                                            name = name,
                                            rawName = b.optString("raw_name", name),
                                            kind = b.optString("kind", "device"),
                                            via = b.optString("via", "BT"),
                                            brand = b.optString("brand", ""),
                                            brandColor = b.optString("brand_color", ""),
                                            percent = b.optInt("percent", 0).coerceIn(0, 100),
                                            charging = b.optBoolean("charging", false),
                                            full = b.optBoolean("full", false),
                                            asleep = b.optBoolean("asleep", false),
                                            connected = b.optBoolean("connected", true),
                                            detail = b.optString("detail", ""),
                                            millivolts = b.optInt("millivolts", 0),
                                            healthPercent = if (b.isNull("health_percent")) null else b.optInt("health_percent"),
                                            drainPerHour = if (b.isNull("drain_per_hour")) null else b.optDouble("drain_per_hour").toFloat(),
                                            estHoursLeft = if (b.isNull("est_hours_left")) null else b.optDouble("est_hours_left").toFloat(),
                                            estFullHours = if (b.isNull("est_full_hours")) null else b.optDouble("est_full_hours").toFloat(),
                                            badge = b.optString("badge", ""),
                                            hidden = b.optBoolean("hidden", false),
                                            alertThreshold = b.optInt("alert_threshold", -1),
                                            history24h = parseSamples(b.optJSONArray("history_24h")),
                                            history7d = parseSamples(b.optJSONArray("history_7d")),
                                            history30d = parseSamples(b.optJSONArray("history_30d")),
                                            chargeSessions = sessions,
                                        )
                                    )
                                }
                            }
                            val alertObj = json.optJSONObject("wireless_alert_settings")
                            val alertSettings = if (alertObj != null) {
                                WirelessAlertSettings(
                                    defaultThreshold = alertObj.optInt("default_threshold", 20),
                                    warn10And5 = alertObj.optBoolean("warn_10_5", true),
                                    notifyFull = alertObj.optBoolean("notify_full", true),
                                )
                            } else WirelessAlertSettings()
                            val npObj = json.optJSONObject("now_playing")
                            val nowPlaying = if (npObj != null && npObj.optString("title", "").isNotBlank()) {
                                NowPlayingInfo(
                                    title = npObj.optString("title", ""),
                                    artist = npObj.optString("artist", ""),
                                    appName = npObj.optString("app_name", "Media"),
                                    isPlaying = npObj.optBoolean("is_playing", false),
                                )
                            } else null
                            val outDev = json.optString("audio_output_name", "")
                            if (outDev.isNotBlank()) _audioOutputName.value = outDev
                            _systemStats.value = SystemStats(
                                cpuName = json.optString("cpu_name", "CPU"),
                                cpuPercent = json.optDouble("cpu_percent", 0.0).toFloat(),
                                cpuTempC = if (json.isNull("cpu_temp_c")) null else json.optDouble("cpu_temp_c").toFloat(),
                                ramUsedGb = json.optDouble("ram_used_gb", 0.0).toFloat(),
                                ramTotalGb = json.optDouble("ram_total_gb", 0.0).toFloat(),
                                ramPercent = json.optDouble("ram_percent", 0.0).toFloat(),
                                gpuName = json.optString("gpu_name", "GPU"),
                                gpuPercent = json.optDouble("gpu_percent", 0.0).toFloat(),
                                vramUsedMb = json.optInt("vram_used_mb", 0),
                                vramTotalMb = json.optInt("vram_total_mb", 0),
                                vramPercent = json.optDouble("vram_percent", 0.0).toFloat(),
                                gpuTempC = if (json.isNull("gpu_temp_c")) null else json.optDouble("gpu_temp_c").toFloat(),
                                diskUsedGb = json.optDouble("disk_used_gb", 0.0).toFloat(),
                                diskTotalGb = json.optDouble("disk_total_gb", 0.0).toFloat(),
                                diskPercent = json.optDouble("disk_percent", 0.0).toFloat(),
                                disks = diskList,
                                netDownKbps = json.optDouble("net_down_kbps", 0.0).toFloat(),
                                netUpKbps = json.optDouble("net_up_kbps", 0.0).toFloat(),
                                pingMs = if (json.isNull("ping_ms")) null else json.optDouble("ping_ms").toFloat(),
                                uptimeSecs = json.optLong("uptime_secs", 0L),
                                wirelessBatteries = battList,
                                wirelessAlertSettings = alertSettings,
                                wirelessBackend = json.optString("wireless_backend", "Native"),
                                nowPlaying = nowPlaying,
                                audioOutputName = outDev,
                            )
                        }
                        "theme_sync" -> {
                            val t = json.optString("theme_id", "graphite")
                            val a = json.optString("accent_id", "teal")
                            val l = json.optBoolean("is_light", false)
                            _themeSyncEvents.tryEmit(Triple(t, a, l))
                        }
                        "audio_output_changed" -> {
                            val name = json.optString("name", "")
                            if (name.isNotBlank()) {
                                _audioOutputName.value = name
                                _systemStats.value = _systemStats.value.copy(audioOutputName = name)
                                _toasts.tryEmit("Audio output: $name")
                            }
                        }
                        "phone_fs_list" -> {
                            val reqId = json.optString("req_id", "")
                            val path = json.optString("path", "")
                            val query = json.optString("query", "")
                            phoneFsExecutor.execute { handlePhoneFsList(reqId, path, query) }
                        }
                        "phone_fs_op" -> {
                            val reqId = json.optString("req_id", "")
                            val op = json.optString("op", "")
                            val path = json.optString("path", "")
                            val newName = json.optString("new_name", "")
                            val destDir = json.optString("dest_dir", "")
                            val srcArr = json.optJSONArray("sources")
                            val sources = buildList {
                                if (srcArr != null) {
                                    for (i in 0 until srcArr.length()) {
                                        add(srcArr.optString(i, ""))
                                    }
                                }
                            }.filter { it.isNotBlank() }
                            phoneFsExecutor.execute {
                                handlePhoneFsOp(reqId, op, path, newName, sources, destDir)
                            }
                        }
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val arr = bytes.toByteArray()
                if (arr.size >= 3 && arr[0] == BIN_GAMEPAD_RUMBLE) {
                    val large = arr[1].toInt() and 0xFF
                    val small = arr[2].toInt() and 0xFF
                    _gamepadRumble.tryEmit(large to small)
                    return
                }
                if (arr.size > 1 && arr[0] == BIN_SCREEN_JPEG) {
                    // Always keep ONLY the newest frame and pipeline ACK before decode so the PC
                    // transmits frame N+1 in parallel while Android decodes frame N!
                    pendingScreenBytes.set(arr)
                    if (decodeScheduled.compareAndSet(false, true)) {
                        decodeExecutor.execute {
                            try {
                                while (true) {
                                    val latest = pendingScreenBytes.getAndSet(null) ?: break
                                    webSocket.send("""{"type":"screen_ack"}""")
                                    val bmp = decodeScreenFrame(latest)
                                    if (bmp != null) {
                                        _screenFrame.value = bmp
                                        val now = System.currentTimeMillis()
                                        if (fpsWindowStartMs == 0L) fpsWindowStartMs = now
                                        fpsFrameCounter++
                                        val elapsed = now - fpsWindowStartMs
                                        if (elapsed >= 1000L) {
                                            _streamFps.value = ((fpsFrameCounter * 1000L) / elapsed).toInt()
                                            fpsFrameCounter = 0
                                            fpsWindowStartMs = now
                                        }
                                    }
                                }
                            } finally {
                                decodeScheduled.set(false)
                                if (pendingScreenBytes.get() != null && decodeScheduled.compareAndSet(false, true)) {
                                    decodeExecutor.execute {
                                        try {
                                            val latest = pendingScreenBytes.getAndSet(null)
                                            if (latest != null) {
                                                webSocket.send("""{"type":"screen_ack"}""")
                                                val bmp = decodeScreenFrame(latest)
                                                if (bmp != null) _screenFrame.value = bmp
                                            }
                                        } finally {
                                            decodeScheduled.set(false)
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        // Dropped superseded frame—still ACK so server keeps flowing
                        webSocket.send("""{"type":"screen_ack"}""")
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                _connected.value = false
                _streaming.value = false
                _toasts.tryEmit("Disconnected from PC")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                _connected.value = false
                _streaming.value = false
                _toasts.tryEmit("Connection lost: ${t.message ?: "offline"}")
            }
        })
    }

    fun disconnect() {
        ws?.close(1000, "User disconnect")
        ws = null
        _connected.value = false
        _streaming.value = false
    }

    fun sendJson(obj: JSONObject) {
        ws?.send(obj.toString())
    }

    fun canSendCameraFrame(): Boolean {
        val socket = ws ?: return false
        // Cap at ~1 frame in flight (96 KB) so stale frames drop on the phone instead of queuing in TCP
        return socket.queueSize() <= 96_000L
    }

    fun sendBinary(prefix: Byte, payload: ByteArray, length: Int = payload.size): Boolean {
        val socket = ws ?: return false
        val limit = when (prefix) {
            BIN_PHONE_SCREEN_JPEG -> 160_000L
            BIN_CAMERA_JPEG -> 96_000L
            else -> 128_000L
        }
        if (socket.queueSize() > limit) return false
        val framed = ByteArray(length + 1)
        framed[0] = prefix
        System.arraycopy(payload, 0, framed, 1, length)
        return socket.send(framed.toByteString(0, framed.size))
    }

    private val gamepadPacket = ByteArray(14).apply { this[0] = BIN_GAMEPAD_STATE }

    fun sendGamepadState(
        mode: Int,
        buttons: Int,
        lt: Int,
        rt: Int,
        lx: Int,
        ly: Int,
        rx: Int,
        ry: Int,
    ): Boolean {
        val socket = ws ?: return false
        if (socket.queueSize() > 16_384L) return false
        gamepadPacket[0] = BIN_GAMEPAD_STATE
        gamepadPacket[1] = (mode and 0xFF).toByte()
        gamepadPacket[2] = (buttons and 0xFF).toByte()
        gamepadPacket[3] = ((buttons ushr 8) and 0xFF).toByte()
        gamepadPacket[4] = (lt.coerceIn(0, 255) and 0xFF).toByte()
        gamepadPacket[5] = (rt.coerceIn(0, 255) and 0xFF).toByte()
        val clx = lx.coerceIn(-32768, 32767)
        val cly = ly.coerceIn(-32768, 32767)
        val crx = rx.coerceIn(-32768, 32767)
        val cry = ry.coerceIn(-32768, 32767)
        gamepadPacket[6] = (clx and 0xFF).toByte()
        gamepadPacket[7] = ((clx ushr 8) and 0xFF).toByte()
        gamepadPacket[8] = (cly and 0xFF).toByte()
        gamepadPacket[9] = ((cly ushr 8) and 0xFF).toByte()
        gamepadPacket[10] = (crx and 0xFF).toByte()
        gamepadPacket[11] = ((crx ushr 8) and 0xFF).toByte()
        gamepadPacket[12] = (cry and 0xFF).toByte()
        gamepadPacket[13] = ((cry ushr 8) and 0xFF).toByte()
        return socket.send(gamepadPacket.toByteString(0, 14))
    }

    fun setGamepadActive(active: Boolean) =
        sendJson(JSONObject().put("type", "set_gamepad_active").put("active", active))

    fun sendPhoneMirrorCaps(fastTouch: Boolean) {
        sendJson(JSONObject().put("type", "phone_mirror_caps").put("fast_touch", fastTouch))
    }

    // Input helpers
    fun mouseMove(dx: Int, dy: Int) = sendJson(JSONObject().put("type", "mouse_move").put("dx", dx).put("dy", dy))
    fun mouseMoveAbs(x: Float, y: Float) = sendJson(JSONObject().put("type", "mouse_move_abs").put("x", x).put("y", y))
    fun mouseClick(button: String = "left", double: Boolean = false) =
        sendJson(JSONObject().put("type", "mouse_click").put("button", button).put("double", double))
    fun mouseTapAbs(x: Float, y: Float, button: String = "left", double: Boolean = false) =
        sendJson(JSONObject().put("type", "mouse_tap_abs").put("x", x).put("y", y).put("button", button).put("double", double))
    fun mouseDownAbs(x: Float, y: Float, button: String = "left") =
        sendJson(JSONObject().put("type", "mouse_down_abs").put("x", x).put("y", y).put("button", button))
    fun mouseUpAbs(x: Float, y: Float, button: String = "left") =
        sendJson(JSONObject().put("type", "mouse_up_abs").put("x", x).put("y", y).put("button", button))
    fun mouseScroll(dx: Int, dy: Int) = sendJson(JSONObject().put("type", "mouse_scroll").put("dx", dx).put("dy", dy))
    fun sendText(text: String) = sendJson(JSONObject().put("type", "key_text").put("text", text))
    fun pressKey(key: String) = sendJson(JSONObject().put("type", "key_press").put("key", key))
    fun runCommand(id: String) = sendJson(JSONObject().put("type", "run_command").put("command_id", id))
    fun addCommand(name: String, command: String, description: String = "") = sendJson(
        JSONObject()
            .put("type", "add_command")
            .put("name", name)
            .put("command", command)
            .put("description", description)
    )
    fun deleteCommand(id: String) = sendJson(JSONObject().put("type", "delete_command").put("command_id", id))
    fun requestCommands() = sendJson(JSONObject().put("type", "request_commands"))
    fun setVolume(level: Int) {
        val clamped = level.coerceIn(0, 100)
        _volumeLevel.value = clamped
        sendJson(JSONObject().put("type", "set_volume").put("level", clamped))
    }
    fun requestVolume() = sendJson(JSONObject().put("type", "request_volume"))
    fun refreshWirelessBatteries() = sendJson(JSONObject().put("type", "refresh_wireless_batteries"))
    fun setWirelessDevicePref(
        key: String,
        alias: String? = null,
        hidden: Boolean? = null,
        alertThreshold: Int? = null,
    ) {
        val obj = JSONObject().put("type", "set_wireless_device_pref").put("key", key)
        if (alias != null) obj.put("alias", alias)
        if (hidden != null) obj.put("hidden", hidden)
        if (alertThreshold != null) obj.put("alert_threshold", alertThreshold)
        sendJson(obj)
    }
    fun setWirelessAlertSettings(defaultThreshold: Int, warn10And5: Boolean, notifyFull: Boolean) =
        sendJson(
            JSONObject()
                .put("type", "set_wireless_alert_settings")
                .put("default_threshold", defaultThreshold)
                .put("warn_10_5", warn10And5)
                .put("notify_full", notifyFull)
        )
    fun clearWirelessHistory(key: String? = null) {
        val obj = JSONObject().put("type", "clear_wireless_history")
        if (key != null) obj.put("key", key)
        sendJson(obj)
    }
    fun setupVirtualDisplay() = sendJson(JSONObject().put("type", "setup_virtual_display"))
    fun requestClipboard() = sendJson(JSONObject().put("type", "request_clipboard"))
    fun pushClipboard(text: String) = sendJson(JSONObject().put("type", "set_clipboard").put("text", text))

    fun setScreenShare(
        enabled: Boolean,
        fps: Int = 30,
        quality: Int = 55,
        maxWidth: Int = 960,
        monitorIndex: Int = 0,
    ) {
        val switchedMonitor = monitorIndex != lastMonitorIndex
        lastMonitorIndex = monitorIndex
        _streaming.value = enabled
        if (!enabled || switchedMonitor) {
            pendingScreenBytes.set(null)
            _screenFrame.value = null
            _streamFps.value = 0
            fpsFrameCounter = 0
            fpsWindowStartMs = 0L
        }
        sendJson(
            JSONObject()
                .put("type", "set_screen_share")
                .put("enabled", enabled)
                .put("fps", fps)
                .put("quality", quality)
                .put("max_width", maxWidth)
                .put("monitor_index", monitorIndex)
        )
    }

    fun setPhoneMic(enabled: Boolean) = sendJson(JSONObject().put("type", "set_phone_mic").put("enabled", enabled))
    fun mediaControl(action: String) {
        if (action == "play_pause") {
            _systemStats.value.nowPlaying?.let { cur ->
                _systemStats.value = _systemStats.value.copy(
                    nowPlaying = cur.copy(isPlaying = !cur.isPlaying)
                )
            }
        }
        sendJson(JSONObject().put("type", "media_control").put("action", action))
    }
    fun switchAudioOutput() = sendJson(JSONObject().put("type", "switch_audio_output"))
    fun syncTheme(themeId: String, accentId: String, isLight: Boolean) = sendJson(
        JSONObject()
            .put("type", "sync_theme")
            .put("theme_id", themeId)
            .put("accent_id", accentId)
            .put("is_light", isLight)
    )
    fun setPhoneCamera(enabled: Boolean) = sendJson(JSONObject().put("type", "set_phone_camera").put("enabled", enabled))
    fun setDesktop2(enabled: Boolean) = sendJson(JSONObject().put("type", "set_desktop2").put("enabled", enabled))
    fun setDesktop2InputMode(isolated: Boolean) = sendJson(JSONObject().put("type", "set_desktop2_input_mode").put("isolated", isolated))
    fun requestDesktop2Status() = sendJson(JSONObject().put("type", "request_desktop2_status"))
    fun requestWindows() = sendJson(JSONObject().put("type", "request_windows"))
    fun moveWindow(hwnd: Long, monitorIndex: Int) = sendJson(
        JSONObject()
            .put("type", "move_window")
            .put("hwnd", hwnd)
            .put("monitor_index", monitorIndex)
    )
    fun launchOnDesktop2(command: String) = sendJson(
        JSONObject()
            .put("type", "launch_on_desktop2")
            .put("command", command)
    )
    fun installVirtualDisplay() = sendJson(JSONObject().put("type", "install_virtual_display"))
    fun setStatsStream(enabled: Boolean, intervalMs: Long = 1000L) = sendJson(
        JSONObject()
            .put("type", "set_stats_stream")
            .put("enabled", enabled)
            .put("interval_ms", intervalMs)
    )

    fun requestAiTrackers() = sendJson(JSONObject().put("type", "request_ai_trackers"))

    fun refreshAiTrackers() = sendJson(JSONObject().put("type", "refresh_ai_trackers"))

    fun upsertAiTracker(
        id: String,
        name: String,
        provider: String,
        apiKey: String = "",
        endpointUrl: String = "",
        remainingPath: String = "",
        totalPath: String = "",
        totalBudget: Float = 100f,
        unit: String = "$",
    ) = sendJson(
        JSONObject()
            .put("type", "upsert_ai_tracker")
            .put(
                "config",
                JSONObject()
                    .put("id", id)
                    .put("name", name)
                    .put("provider", provider)
                    .put("api_key", apiKey)
                    .put("endpoint_url", endpointUrl)
                    .put("remaining_path", remainingPath)
                    .put("total_path", totalPath)
                    .put("total_budget", totalBudget.toDouble())
                    .put("unit", unit)
                    .put("enabled", true)
            )
    )

    fun deleteAiTracker(id: String) = sendJson(
        JSONObject()
            .put("type", "delete_ai_tracker")
            .put("id", id)
    )

    fun requestAudioSessions() = sendJson(JSONObject().put("type", "request_audio_sessions"))
    fun setAppVolume(pid: Int, level: Int) = sendJson(
        JSONObject().put("type", "set_app_volume").put("pid", pid).put("level", level.coerceIn(0, 100))
    )
    fun setAppMute(pid: Int, muted: Boolean) = sendJson(
        JSONObject().put("type", "set_app_mute").put("pid", pid).put("muted", muted)
    )

    fun requestProcesses() = sendJson(JSONObject().put("type", "request_processes"))
    fun killProcess(pid: Int) = sendJson(JSONObject().put("type", "kill_process").put("pid", pid))

    fun requestAiCoding() = sendJson(JSONObject().put("type", "request_ai_coding"))
    fun respondAiApproval(id: String, decision: String, replyText: String? = null) {
        val obj = JSONObject()
            .put("type", "respond_ai_approval")
            .put("id", id)
            .put("decision", decision)
        if (!replyText.isNullOrBlank()) obj.put("reply_text", replyText)
        sendJson(obj)
    }
    fun runAiPrompt(
        tool: String,
        prompt: String,
        cwd: String? = null,
        model: String? = null,
        effort: String = "medium",
        attachments: List<String> = emptyList(),
        replyToId: String? = null,
    ) {
        val obj = JSONObject()
            .put("type", "run_ai_prompt")
            .put("tool", tool)
            .put("prompt", prompt)
            .put("effort", effort)
        if (!model.isNullOrBlank() && model != "default") obj.put("model", model)
        if (!cwd.isNullOrBlank()) obj.put("cwd", cwd)
        if (!replyToId.isNullOrBlank()) obj.put("reply_to_id", replyToId)
        if (attachments.isNotEmpty()) {
            val arr = JSONArray()
            attachments.forEach { arr.put(it) }
            obj.put("attachments", arr)
        }
        sendJson(obj)
    }
    fun stopAiPrompt(id: String) =
        sendJson(JSONObject().put("type", "stop_ai_prompt").put("id", id))
    fun deleteAiPrompt(id: String) =
        sendJson(JSONObject().put("type", "delete_ai_prompt").put("id", id))
    fun clearAiPrompts() =
        sendJson(JSONObject().put("type", "clear_ai_prompts"))
    fun installAiHooks() = sendJson(JSONObject().put("type", "install_ai_hooks"))
    fun testAiApproval() = sendJson(JSONObject().put("type", "test_ai_approval"))

    fun requestClipboardHistory() = sendJson(JSONObject().put("type", "request_clipboard_history"))
    fun copyClipboardToPc(mode: String, id: String? = null) {
        val obj = JSONObject()
            .put("type", "copy_clipboard_to_pc")
            .put("mode", mode)
        if (!id.isNullOrBlank()) obj.put("id", id)
        sendJson(obj)
    }

    suspend fun uploadAiAttachment(uri: Uri): Pair<String, String>? = withContext(Dispatchers.IO) {
        if (!_connected.value) return@withContext null
        try {
            val resolver = context.contentResolver
            val (fileName, _) = queryFileMeta(resolver, uri)
            val mime = resolver.getType(uri) ?: "application/octet-stream"
            val bytes = resolver.openInputStream(uri)?.use { it.readBytes() } ?: return@withContext null
            val body = bytes.toRequestBody(mime.toMediaType())
            val multipart = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("file", fileName, body)
                .build()
            val req = Request.Builder()
                .url("http://$currentIp:$currentPort/api/ai-attachment")
                .header("x-onecontroll-token", currentToken)
                .post(multipart)
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                val j = JSONObject(resp.body?.string() ?: return@withContext null)
                val pcPath = j.optString("path", "")
                val name = j.optString("name", fileName)
                if (pcPath.isNotBlank()) Pair(pcPath, name) else null
            }
        } catch (e: Exception) {
            _toasts.tryEmit("Attachment upload failed: ${e.message}")
            null
        }
    }

    suspend fun uploadClipboardImage(uri: Uri): Boolean = withContext(Dispatchers.IO) {
        if (!_connected.value) return@withContext false
        try {
            val resolver = context.contentResolver
            val (fileName, _) = queryFileMeta(resolver, uri)
            val mime = resolver.getType(uri) ?: "image/png"
            val bytes = resolver.openInputStream(uri)?.use { it.readBytes() } ?: return@withContext false
            val body = bytes.toRequestBody(mime.toMediaType())
            val multipart = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("file", fileName, body)
                .build()
            val req = Request.Builder()
                .url("http://$currentIp:$currentPort/api/clipboard/image")
                .header("x-onecontroll-token", currentToken)
                .post(multipart)
                .build()
            http.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    _toasts.tryEmit("Image copied to PC clipboard")
                    true
                } else {
                    _toasts.tryEmit("Image sync failed (${resp.code})")
                    false
                }
            }
        } catch (e: Exception) {
            _toasts.tryEmit("Image sync failed: ${e.message}")
            false
        }
    }

    suspend fun fetchClipboardImageBytes(imageId: String): ByteArray? = withContext(Dispatchers.IO) {
        if (!_connected.value || imageId.isBlank()) return@withContext null
        try {
            val req = Request.Builder()
                .url("http://$currentIp:$currentPort/api/clipboard/image/$imageId")
                .header("x-onecontroll-token", currentToken)
                .get()
                .build()
            http.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.bytes() else null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun copyImageBytesToPhoneClipboard(bytes: ByteArray, fileName: String): Boolean {
        return try {
            val dir = java.io.File(context.cacheDir, "clip").apply { mkdirs() }
            val file = java.io.File(dir, "$fileName.png")
            file.writeBytes(bytes)
            val uri = androidx.core.content.FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file
            )
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newUri(context.contentResolver, "Image", uri))
            _toasts.tryEmit("Image copied to phone clipboard")
            true
        } catch (e: Exception) {
            _toasts.tryEmit("Copy image failed: ${e.message}")
            false
        }
    }
    fun requestNotifications() = sendJson(JSONObject().put("type", "request_notifications"))
    fun pushNotification(app: String, title: String, body: String) = sendJson(
        JSONObject()
            .put("type", "push_notification")
            .put("app", app)
            .put("title", title)
            .put("body", body)
    )

    /**
     * Seamless USB <-> Wi-Fi / Tailscale connect:
     * Probes `127.0.0.1:<port>` (USB adb reverse) first; falls back to saved LAN/Tailscale IP.
     */
    suspend fun smartConnect(pc: SavedPc) = withContext(Dispatchers.IO) {
        val usbAvailable = runCatching {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", pc.port), 300)
                true
            }
        }.getOrDefault(false)
        val targetIp = if (usbAvailable) "127.0.0.1" else pc.ip
        connect(targetIp, pc.port, pc.token, pc.pcName)
    }

    fun updatePcMac(ip: String, port: Int, mac: String) {
        val updated = _savedPcs.value.map {
            if (it.ip == ip && it.port == port) it.copy(mac = mac.trim()) else it
        }
        persistSavedPcs(updated)
    }

    suspend fun sendWakeOnLan(macRaw: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val hex = macRaw.replace(":", "").replace("-", "").trim()
            require(hex.length == 12) { "Invalid MAC address (expected AA:BB:CC:DD:EE:FF)" }
            val macBytes = ByteArray(6) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
            val packet = ByteArray(6 + 16 * 6)
            for (i in 0 until 6) packet[i] = 0xFF.toByte()
            for (i in 0 until 16) System.arraycopy(macBytes, 0, packet, 6 + i * 6, 6)
            DatagramSocket().use { sock ->
                sock.broadcast = true
                sock.send(DatagramPacket(packet, packet.size, InetAddress.getByName("255.255.255.255"), 9))
            }
        }
    }

    // Streaming File Share
    suspend fun refreshFiles() = withContext(Dispatchers.IO) {
        if (!_connected.value) return@withContext
        try {
            val req = Request.Builder()
                .url("http://$currentIp:$currentPort/api/files")
                .header("x-onecontroll-token", currentToken)
                .get()
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext
                val arr = JSONArray(resp.body?.string() ?: "[]")
                val list = mutableListOf<RemoteFile>()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    list.add(RemoteFile(o.getString("name"), o.optLong("size_bytes", 0L)))
                }
                _remoteFiles.value = list
            }
        } catch (e: Exception) {
            _toasts.tryEmit("Failed to list files: ${e.message}")
        }
    }

    suspend fun uploadUri(uri: Uri) = withContext(Dispatchers.IO) {
        if (!_connected.value) return@withContext
        val resolver = context.contentResolver
        val (fileName, fileSize) = queryFileMeta(resolver, uri)
        _transfer.value = TransferProgress(fileName, "Uploading", 0f, true)

        try {
            val mime = resolver.getType(uri) ?: "application/octet-stream"
            val progressBody = object : RequestBody() {
                override fun contentType(): MediaType = mime.toMediaType()
                override fun contentLength(): Long = if (fileSize > 0) fileSize else -1L
                override fun writeTo(sink: BufferedSink) {
                    resolver.openInputStream(uri)?.use { input ->
                        val buffer = ByteArray(64 * 1024)
                        var uploaded = 0L
                        var read: Int
                        while (input.read(buffer).also { read = it } != -1) {
                            sink.write(buffer, 0, read)
                            uploaded += read
                            if (fileSize > 0) {
                                _transfer.value = TransferProgress(
                                    fileName,
                                    "Uploading",
                                    (uploaded.toFloat() / fileSize).coerceIn(0f, 1f),
                                    true
                                )
                            }
                        }
                    }
                }
            }

            val multipart = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("file", fileName, progressBody)
                .build()

            val req = Request.Builder()
                .url("http://$currentIp:$currentPort/api/files")
                .header("x-onecontroll-token", currentToken)
                .post(multipart)
                .build()

            http.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    _toasts.tryEmit("Sent $fileName to PC")
                } else {
                    _toasts.tryEmit("Upload failed (${resp.code})")
                }
            }
        } catch (e: Exception) {
            _toasts.tryEmit("Upload error: ${e.message}")
        } finally {
            _transfer.value = null
            refreshFiles()
        }
    }

    suspend fun downloadFile(filename: String) = withContext(Dispatchers.IO) {
        if (!_connected.value) return@withContext
        _transfer.value = TransferProgress(filename, "Downloading", 0f, true)
        try {
            val req = Request.Builder()
                .url("http://$currentIp:$currentPort/api/files/${Uri.encode(filename)}")
                .header("x-onecontroll-token", currentToken)
                .get()
                .build()

            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    _toasts.tryEmit("Download failed (${resp.code})")
                    return@withContext
                }
                val body = resp.body ?: return@withContext
                val total = body.contentLength()
                val input = body.byteStream()

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, filename)
                        put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/OneControll")
                    }
                    val outUri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: throw Exception("Cannot create file in Downloads")
                    context.contentResolver.openOutputStream(outUri)?.use { out ->
                        copyWithProgress(input, out, total, filename)
                    }
                } else {
                    val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "OneControll")
                    dir.mkdirs()
                    FileOutputStream(File(dir, filename)).use { out ->
                        copyWithProgress(input, out, total, filename)
                    }
                }
                _toasts.tryEmit("Saved $filename to Downloads/OneControll")
            }
        } catch (e: Exception) {
            _toasts.tryEmit("Download error: ${e.message}")
        } finally {
            _transfer.value = null
        }
    }

    private fun copyWithProgress(
        input: java.io.InputStream,
        out: java.io.OutputStream,
        total: Long,
        filename: String,
    ) {
        val buf = ByteArray(64 * 1024)
        var done = 0L
        var read: Int
        while (input.read(buf).also { read = it } != -1) {
            out.write(buf, 0, read)
            done += read
            if (total > 0) {
                _transfer.value = TransferProgress(
                    filename,
                    "Downloading",
                    (done.toFloat() / total).coerceIn(0f, 1f),
                    true
                )
            }
        }
    }

    private fun queryFileMeta(resolver: ContentResolver, uri: Uri): Pair<String, Long> {
        var name = "file.bin"
        var size = -1L
        resolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0) name = cursor.getString(nameIdx) ?: name
                if (sizeIdx >= 0) size = cursor.getLong(sizeIdx)
            }
        }
        return name to size
    }

    // ------------------------------------------------------------------ Full PC File Explorer API

    suspend fun fetchPcDrives(): Pair<List<PcDrive>, List<PcShortcut>> = withContext(Dispatchers.IO) {
        if (!_connected.value) return@withContext emptyList<PcDrive>() to emptyList()
        try {
            val req = Request.Builder()
                .url("http://$currentIp:$currentPort/api/fs/drives")
                .header("x-onecontroll-token", currentToken)
                .get()
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext emptyList<PcDrive>() to emptyList()
                val j = JSONObject(resp.body?.string() ?: return@withContext emptyList<PcDrive>() to emptyList())
                val dArr = j.optJSONArray("drives") ?: JSONArray()
                val drives = List(dArr.length()) { i ->
                    val o = dArr.getJSONObject(i)
                    PcDrive(
                        mount = o.optString("mount", ""),
                        label = o.optString("label", ""),
                        fsType = o.optString("fs_type", ""),
                        freeBytes = o.optLong("free_bytes", 0L),
                        totalBytes = o.optLong("total_bytes", 0L),
                    )
                }
                val sArr = j.optJSONArray("shortcuts") ?: JSONArray()
                val shortcuts = List(sArr.length()) { i ->
                    val o = sArr.getJSONObject(i)
                    PcShortcut(o.optString("name", ""), o.optString("path", ""))
                }
                drives to shortcuts
            }
        } catch (_: Exception) {
            emptyList<PcDrive>() to emptyList()
        }
    }

    suspend fun listPcDir(
        path: String,
        query: String = "",
        kind: String = "all",
        sort: String = "name",
        desc: Boolean = false,
    ): Triple<String, String?, List<PcFsEntry>>? = withContext(Dispatchers.IO) {
        if (!_connected.value) return@withContext null
        try {
            val url = buildString {
                append("http://$currentIp:$currentPort/api/fs/list?path=${Uri.encode(path)}")
                if (query.isNotBlank()) append("&query=${Uri.encode(query)}")
                if (kind.isNotBlank() && kind != "all") append("&kind=${Uri.encode(kind)}")
                append("&sort=${Uri.encode(sort)}&desc=$desc")
            }
            val req = Request.Builder()
                .url(url)
                .header("x-onecontroll-token", currentToken)
                .get()
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                val j = JSONObject(resp.body?.string() ?: return@withContext null)
                val resolvedPath = j.optString("path", path)
                val parent = if (j.isNull("parent")) null else j.optString("parent", "").takeIf { it.isNotBlank() }
                val arr = j.optJSONArray("entries") ?: JSONArray()
                val entries = List(arr.length()) { i ->
                    val o = arr.getJSONObject(i)
                    PcFsEntry(
                        name = o.optString("name", ""),
                        path = o.optString("path", ""),
                        isDir = o.optBoolean("is_dir", false),
                        sizeBytes = o.optLong("size_bytes", 0L),
                        modifiedMs = o.optLong("modified_ms", 0L),
                        ext = o.optString("ext", ""),
                        kind = o.optString("kind", "file"),
                    )
                }
                Triple(resolvedPath, parent, entries)
            }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun fsPostJson(endpoint: String, body: JSONObject): String? = withContext(Dispatchers.IO) {
        if (!_connected.value) return@withContext "Not connected"
        try {
            val req = Request.Builder()
                .url("http://$currentIp:$currentPort/api/fs/$endpoint")
                .header("x-onecontroll-token", currentToken)
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()
            http.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) null
                else resp.body?.string()?.takeIf { it.isNotBlank() } ?: "HTTP ${resp.code}"
            }
        } catch (e: Exception) {
            e.message ?: "Request failed"
        }
    }

    suspend fun fsMkdir(dirPath: String, name: String): String? =
        fsPostJson("mkdir", JSONObject().put("path", dirPath).put("name", name))

    suspend fun fsRename(fullPath: String, newName: String): String? =
        fsPostJson("rename", JSONObject().put("path", fullPath).put("new_name", newName))

    suspend fun fsDelete(paths: List<String>): String? {
        val arr = JSONArray().apply { paths.forEach { put(it) } }
        return fsPostJson("delete", JSONObject().put("paths", arr))
    }

    suspend fun fsCopy(sources: List<String>, destDir: String): String? {
        val arr = JSONArray().apply { sources.forEach { put(it) } }
        return fsPostJson("copy", JSONObject().put("sources", arr).put("dest_dir", destDir))
    }

    suspend fun fsMove(sources: List<String>, destDir: String): String? {
        val arr = JSONArray().apply { sources.forEach { put(it) } }
        return fsPostJson("move", JSONObject().put("sources", arr).put("dest_dir", destDir))
    }

    suspend fun fsOpenOnPc(fullPath: String): String? =
        fsPostJson("open", JSONObject().put("path", fullPath))

    suspend fun fsDownloadFile(fullPath: String, filename: String) = withContext(Dispatchers.IO) {
        if (!_connected.value) return@withContext
        _transfer.value = TransferProgress(filename, "Downloading", 0f, true)
        try {
            val req = Request.Builder()
                .url("http://$currentIp:$currentPort/api/fs/download?path=${Uri.encode(fullPath)}")
                .header("x-onecontroll-token", currentToken)
                .get()
                .build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    _toasts.tryEmit("Download failed (${resp.code})")
                    return@withContext
                }
                val body = resp.body ?: return@withContext
                val total = body.contentLength()
                val input = body.byteStream()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, filename)
                        put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/OneControll")
                    }
                    val outUri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: throw Exception("Cannot create file in Downloads")
                    context.contentResolver.openOutputStream(outUri)?.use { out ->
                        copyWithProgress(input, out, total, filename)
                    }
                } else {
                    val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "OneControll")
                    dir.mkdirs()
                    FileOutputStream(File(dir, filename)).use { out ->
                        copyWithProgress(input, out, total, filename)
                    }
                }
                _toasts.tryEmit("Saved $filename to Downloads/OneControll")
            }
        } catch (e: Exception) {
            _toasts.tryEmit("Download error: ${e.message}")
        } finally {
            _transfer.value = null
        }
    }

    suspend fun fsUploadUriToDir(uri: Uri, targetDir: String) = withContext(Dispatchers.IO) {
        if (!_connected.value) return@withContext
        val resolver = context.contentResolver
        val (fileName, fileSize) = queryFileMeta(resolver, uri)
        _transfer.value = TransferProgress(fileName, "Uploading", 0f, true)
        try {
            val mime = resolver.getType(uri) ?: "application/octet-stream"
            val progressBody = object : RequestBody() {
                override fun contentType(): MediaType = mime.toMediaType()
                override fun contentLength(): Long = if (fileSize > 0) fileSize else -1L
                override fun writeTo(sink: BufferedSink) {
                    resolver.openInputStream(uri)?.use { input ->
                        val buffer = ByteArray(64 * 1024)
                        var uploaded = 0L
                        var read: Int
                        while (input.read(buffer).also { read = it } != -1) {
                            sink.write(buffer, 0, read)
                            uploaded += read
                            if (fileSize > 0) {
                                _transfer.value = TransferProgress(
                                    fileName,
                                    "Uploading",
                                    (uploaded.toFloat() / fileSize).coerceIn(0f, 1f),
                                    true
                                )
                            }
                        }
                    }
                }
            }
            val multipart = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("file", fileName, progressBody)
                .build()
            val req = Request.Builder()
                .url("http://$currentIp:$currentPort/api/fs/upload?dir=${Uri.encode(targetDir)}")
                .header("x-onecontroll-token", currentToken)
                .post(multipart)
                .build()
            http.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    _toasts.tryEmit("Uploaded $fileName")
                } else {
                    _toasts.tryEmit("Upload failed (${resp.code})")
                }
            }
        } catch (e: Exception) {
            _toasts.tryEmit("Upload error: ${e.message}")
        } finally {
            _transfer.value = null
        }
    }

    // ── PC -> Phone Storage Explorer ───────────────────────────────────────────
    private val phoneFsExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var lastPhoneFsPath: String = ""
    @Volatile private var lastPhoneFsQuery: String = ""

    fun hasAllFilesAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            true
        }
    }

    fun refreshLastPhoneFs() {
        if (!_connected.value) return
        val p = lastPhoneFsPath.ifBlank { phoneStorageRoot().absolutePath }
        val q = lastPhoneFsQuery
        phoneFsExecutor.execute {
            handlePhoneFsList("pfs-resume-${System.currentTimeMillis()}", p, q)
        }
    }

    private fun openAllFilesAccessSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val intent = Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:${context.packageName}")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            }.onFailure {
                runCatching {
                    val fallback = Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(fallback)
                }
            }
        }
    }

    private fun phoneStorageRoot(): File =
        Environment.getExternalStorageDirectory() ?: File("/storage/emulated/0")

    private fun classifyPhoneFileKind(file: File): String {
        if (file.isDirectory) return "folder"
        return when (file.extension.lowercase()) {
            "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "svg" -> "image"
            "mp4", "mkv", "mov", "avi", "webm", "3gp" -> "video"
            "mp3", "wav", "flac", "aac", "ogg", "m4a" -> "audio"
            "pdf", "doc", "docx", "txt", "md", "rtf", "xls", "xlsx", "ppt", "pptx", "csv" -> "doc"
            "zip", "rar", "7z", "tar", "gz", "apk" -> "archive"
            "kt", "java", "rs", "py", "js", "ts", "json", "xml", "html", "css", "sh", "toml", "yaml", "yml" -> "code"
            else -> "file"
        }
    }

    private fun handlePhoneFsList(reqId: String, rawPath: String, query: String) {
        val root = phoneStorageRoot()
        val target = if (rawPath.isBlank()) root else File(rawPath)
        val dir = if (target.exists() && target.isDirectory) target else root
        lastPhoneFsPath = dir.absolutePath
        lastPhoneFsQuery = query
        val hasPerm = hasAllFilesAccess()
        val q = query.trim().lowercase()

        val rawList = runCatching { dir.listFiles()?.toList() }.getOrNull()
        val entriesArr = JSONArray()
        val seenPaths = HashSet<String>()
        if (rawList != null) {
            val filtered = rawList
                .filter { f -> q.isEmpty() || f.name.lowercase().contains(q) }
                .sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() })
                .take(300)
            for (f in filtered) {
                seenPaths.add(f.absolutePath)
                entriesArr.put(
                    JSONObject()
                        .put("name", f.name)
                        .put("path", f.absolutePath)
                        .put("is_dir", f.isDirectory)
                        .put("size_bytes", if (f.isDirectory) 0L else f.length())
                        .put("modified_ms", f.lastModified())
                        .put("kind", classifyPhoneFileKind(f))
                )
            }
        }

        // MediaStore fallback when All Files Access isn't granted yet (Android 11+ scoped storage hides non-owned files from listFiles())
        if (!hasPerm && entriesArr.length() < 300) {
            runCatching {
                val prefix = dir.absolutePath.trimEnd('/') + "/"
                val proj = arrayOf(
                    MediaStore.Files.FileColumns.DATA,
                    MediaStore.Files.FileColumns.DISPLAY_NAME,
                    MediaStore.Files.FileColumns.SIZE,
                    MediaStore.Files.FileColumns.DATE_MODIFIED
                )
                context.contentResolver.query(
                    MediaStore.Files.getContentUri("external"),
                    proj,
                    "${MediaStore.Files.FileColumns.DATA} LIKE ?",
                    arrayOf("$prefix%"),
                    "${MediaStore.Files.FileColumns.DISPLAY_NAME} ASC"
                )?.use { cur ->
                    val dataIdx = cur.getColumnIndex(MediaStore.Files.FileColumns.DATA)
                    val nameIdx = cur.getColumnIndex(MediaStore.Files.FileColumns.DISPLAY_NAME)
                    val sizeIdx = cur.getColumnIndex(MediaStore.Files.FileColumns.SIZE)
                    val modIdx = cur.getColumnIndex(MediaStore.Files.FileColumns.DATE_MODIFIED)
                    while (cur.moveToNext() && entriesArr.length() < 300) {
                        val filePath = if (dataIdx >= 0) cur.getString(dataIdx) else continue
                        if (filePath.isNullOrBlank() || !filePath.startsWith(prefix)) continue
                        val rel = filePath.removePrefix(prefix)
                        if (rel.contains('/')) continue // direct children only
                        if (!seenPaths.add(filePath)) continue
                        val name = (if (nameIdx >= 0) cur.getString(nameIdx) else null) ?: rel
                        if (q.isNotEmpty() && !name.lowercase().contains(q)) continue
                        val size = if (sizeIdx >= 0) cur.getLong(sizeIdx) else 0L
                        val modMs = if (modIdx >= 0) cur.getLong(modIdx) * 1000L else 0L
                        val f = File(filePath)
                        entriesArr.put(
                            JSONObject()
                                .put("name", name)
                                .put("path", filePath)
                                .put("is_dir", false)
                                .put("size_bytes", size)
                                .put("modified_ms", modMs)
                                .put("kind", classifyPhoneFileKind(f))
                        )
                    }
                }
            }
        }

        val rootPath = root.absolutePath
        val parentPath = if (dir.absolutePath == rootPath || dir.parentFile == null) {
            null
        } else {
            dir.parentFile?.absolutePath
        }

        val errMsg = when {
            !hasPerm -> "All Files Access not granted on phone — tap 'Grant Access on Phone' to view all files"
            rawList == null -> "Cannot read this folder"
            else -> null
        }

        val reply = JSONObject()
            .put("type", "phone_fs_list_result")
            .put("req_id", reqId)
            .put("path", dir.absolutePath)
            .put("parent", parentPath ?: JSONObject.NULL)
            .put("entries", entriesArr)
            .put("permission_needed", !hasPerm)
            .put("error", errMsg ?: JSONObject.NULL)
        sendJson(reply)
    }

    private fun uniqueChild(destDir: File, baseName: String): File {
        var candidate = File(destDir, baseName)
        if (!candidate.exists()) return candidate
        val dot = baseName.lastIndexOf('.')
        val stem = if (dot > 0) baseName.substring(0, dot) else baseName
        val ext = if (dot > 0) baseName.substring(dot) else ""
        var n = 1
        while (candidate.exists()) {
            candidate = File(destDir, "$stem ($n)$ext")
            n++
        }
        return candidate
    }

    private fun handlePhoneFsOp(
        reqId: String,
        op: String,
        path: String,
        newName: String,
        sources: List<String>,
        destDir: String,
    ) {
        fun sendResult(ok: Boolean, msg: String) {
            sendJson(
                JSONObject()
                    .put("type", "phone_fs_op_result")
                    .put("req_id", reqId)
                    .put("ok", ok)
                    .put("message", msg)
            )
        }

        try {
            when (op) {
                "request_permission" -> {
                    openAllFilesAccessSettings()
                    sendResult(false, "Opened All Files Access settings on phone — enable the toggle, then click Refresh")
                }
                "mkdir" -> {
                    val parent = File(if (destDir.isNotBlank()) destDir else path)
                    val clean = newName.trim().replace("/", "_").replace("\\", "_")
                    if (clean.isEmpty()) return sendResult(false, "Folder name cannot be empty")
                    val created = File(parent, clean).mkdirs()
                    if (created) sendResult(true, "Created folder '$clean'")
                    else sendResult(false, "Could not create folder '$clean' (check All Files Access)")
                }
                "rename" -> {
                    val src = File(path)
                    val clean = newName.trim().replace("/", "_").replace("\\", "_")
                    if (!src.exists()) return sendResult(false, "Item not found")
                    if (clean.isEmpty()) return sendResult(false, "New name cannot be empty")
                    val dst = File(src.parentFile, clean)
                    if (src.renameTo(dst)) sendResult(true, "Renamed to '$clean'")
                    else sendResult(false, "Rename failed (check All Files Access)")
                }
                "delete" -> {
                    val targets = if (sources.isNotEmpty()) sources else listOf(path).filter { it.isNotBlank() }
                    var deleted = 0
                    for (p in targets) {
                        val f = File(p)
                        if (f.exists() && f.deleteRecursively()) deleted++
                    }
                    if (deleted > 0) sendResult(true, "Deleted $deleted item(s)")
                    else sendResult(false, "Delete failed (check All Files Access)")
                }
                "copy", "move" -> {
                    val dstDirFile = File(destDir)
                    if (!dstDirFile.exists() || !dstDirFile.isDirectory) {
                        return sendResult(false, "Destination folder not found")
                    }
                    val targets = if (sources.isNotEmpty()) sources else listOf(path).filter { it.isNotBlank() }
                    var count = 0
                    for (p in targets) {
                        val src = File(p)
                        if (!src.exists()) continue
                        val dst = uniqueChild(dstDirFile, src.name)
                        if (op == "move") {
                            if (src.renameTo(dst)) {
                                count++
                            } else {
                                src.copyRecursively(dst, overwrite = true)
                                src.deleteRecursively()
                                count++
                            }
                        } else {
                            src.copyRecursively(dst, overwrite = true)
                            count++
                        }
                    }
                    val verb = if (op == "move") "Moved" else "Copied"
                    if (count > 0) sendResult(true, "$verb $count item(s)")
                    else sendResult(false, "$verb failed (check All Files Access)")
                }
                "upload_to_pc" -> {
                    val src = File(path)
                    if (!src.exists() || !src.isFile) return sendResult(false, "File not found on phone")
                    val reqBody = object : RequestBody() {
                        override fun contentType(): MediaType = "application/octet-stream".toMediaType()
                        override fun contentLength(): Long = src.length()
                        override fun writeTo(sink: BufferedSink) {
                            src.inputStream().use { input ->
                                val buf = ByteArray(64 * 1024)
                                var n: Int
                                while (input.read(buf).also { n = it } != -1) {
                                    sink.write(buf, 0, n)
                                }
                            }
                        }
                    }
                    val multipart = MultipartBody.Builder()
                        .setType(MultipartBody.FORM)
                        .addFormDataPart("file", src.name, reqBody)
                        .build()
                    val req = Request.Builder()
                        .url("http://$currentIp:$currentPort/api/files")
                        .header("x-onecontroll-token", currentToken)
                        .post(multipart)
                        .build()
                    http.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            sendResult(true, "Saved '${src.name}' to PC downloads")
                        } else {
                            sendResult(false, "PC upload failed (HTTP ${resp.code})")
                        }
                    }
                }
                "download_from_pc" -> {
                    val dstDirFile = File(if (destDir.isNotBlank()) destDir else phoneStorageRoot().absolutePath)
                    dstDirFile.mkdirs()
                    val fileName = newName.ifBlank { File(path.replace('\\', '/')).name.ifBlank { "file_from_pc" } }
                    val dst = uniqueChild(dstDirFile, fileName)
                    val req = Request.Builder()
                        .url("http://$currentIp:$currentPort/api/fs/download?path=${Uri.encode(path)}")
                        .header("x-onecontroll-token", currentToken)
                        .get()
                        .build()
                    http.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            return sendResult(false, "PC download failed (HTTP ${resp.code})")
                        }
                        val body = resp.body ?: return sendResult(false, "Empty file from PC")
                        FileOutputStream(dst).use { out ->
                            body.byteStream().use { input ->
                                input.copyTo(out, bufferSize = 64 * 1024)
                            }
                        }
                        sendResult(true, "Sent '${dst.name}' to phone")
                    }
                }
                else -> sendResult(false, "Unknown phone FS op: $op")
            }
        } catch (e: Exception) {
            sendResult(false, "Phone FS error: ${e.message ?: "failed"}")
        }
    }
}

fun formatBytes(bytes: Long): String {
    val kb = 1024.0
    val mb = kb * 1024.0
    val gb = mb * 1024.0
    return when {
        bytes >= gb -> String.format("%.2f GB", bytes / gb)
        bytes >= mb -> String.format("%.1f MB", bytes / mb)
        bytes >= kb -> String.format("%.1f KB", bytes / kb)
        else -> "$bytes B"
    }
}
