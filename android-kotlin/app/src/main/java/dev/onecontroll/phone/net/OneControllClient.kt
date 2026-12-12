package dev.onecontroll.phone.net

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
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
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

const val BIN_SCREEN_JPEG: Byte = 0x01
const val BIN_CAMERA_JPEG: Byte = 0x02
const val BIN_MIC_PCM16: Byte = 0x03

data class DiscoveredPc(val pcName: String, val ip: String, val port: Int)
data class SavedPc(val pcName: String, val ip: String, val port: Int, val token: String)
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

    // Dedicated latest-frame-only decoder so OkHttp's WebSocket reader thread NEVER stalls!
    private val pendingScreenBytes = AtomicReference<ByteArray?>(null)
    private val decodeScheduled = AtomicBoolean(false)
    private val decodeExecutor = Executors.newSingleThreadExecutor()
    private val fastDecodeOpts = BitmapFactory.Options().apply {
        inPreferredConfig = Bitmap.Config.RGB_565
    }

    private val _streaming = MutableStateFlow(false)
    val streaming = _streaming.asStateFlow()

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

    private val _volumeLevel = MutableStateFlow(50)
    val volumeLevel = _volumeLevel.asStateFlow()

    private val _volumeMuted = MutableStateFlow(false)
    val volumeMuted = _volumeMuted.asStateFlow()

    private val _toasts = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val toasts = _toasts.asSharedFlow()

    private val _clipboardFromPc = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val clipboardFromPc = _clipboardFromPc.asSharedFlow()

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
                            )
                        }
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val arr = bytes.toByteArray()
                if (arr.size > 1 && arr[0] == BIN_SCREEN_JPEG) {
                    // Always keep ONLY the newest frame and ACK immediately after scheduling decode
                    pendingScreenBytes.set(arr)
                    if (decodeScheduled.compareAndSet(false, true)) {
                        decodeExecutor.execute {
                            try {
                                while (true) {
                                    val latest = pendingScreenBytes.getAndSet(null) ?: break
                                    val bmp = BitmapFactory.decodeByteArray(latest, 1, latest.size - 1, fastDecodeOpts)
                                    if (bmp != null) {
                                        _screenFrame.value = bmp
                                    }
                                    webSocket.send("""{"type":"screen_ack"}""")
                                }
                            } finally {
                                decodeScheduled.set(false)
                                if (pendingScreenBytes.get() != null && decodeScheduled.compareAndSet(false, true)) {
                                    decodeExecutor.execute {
                                        try {
                                            val latest = pendingScreenBytes.getAndSet(null)
                                            if (latest != null) {
                                                val bmp = BitmapFactory.decodeByteArray(latest, 1, latest.size - 1, fastDecodeOpts)
                                                if (bmp != null) _screenFrame.value = bmp
                                                webSocket.send("""{"type":"screen_ack"}""")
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

    fun sendBinary(prefix: Byte, payload: ByteArray, length: Int = payload.size): Boolean {
        val socket = ws ?: return false
        // Tight backpressure for camera (48 KB = max 1 frame in flight) so pings & control never starve
        val limit = if (prefix == BIN_CAMERA_JPEG) 48_000L else 128_000L
        if (socket.queueSize() > limit) return false
        val framed = ByteArray(length + 1)
        framed[0] = prefix
        System.arraycopy(payload, 0, framed, 1, length)
        return socket.send(framed.toByteString(0, framed.size))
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
        _streaming.value = enabled
        if (!enabled) _screenFrame.value = null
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
