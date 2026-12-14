package dev.onecontroll.phone.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.util.Range
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import dev.onecontroll.phone.MainActivity
import dev.onecontroll.phone.media.CameraFrameEncoder
import dev.onecontroll.phone.media.PhoneMicStreamer
import dev.onecontroll.phone.media.PhoneScreenStreamer
import dev.onecontroll.phone.net.AiApprovalRequest
import dev.onecontroll.phone.net.AiPromptResult
import dev.onecontroll.phone.net.OneControllClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors

/**
 * Process-wide session holder so WebSocket, Mic, Camera, Screen, and Stats survive tab switches
 * and backgrounding until the user explicitly taps Stop or Disconnect.
 */
object OneControllSession {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Volatile
    private var _client: OneControllClient? = null
    @Volatile
    private var _mic: PhoneMicStreamer? = null
    @Volatile
    private var _screenMirror: PhoneScreenStreamer? = null

    private val _cameraActive = MutableStateFlow(false)
    val cameraActive = _cameraActive.asStateFlow()

    private val _phoneMirrorActive = MutableStateFlow(false)
    val phoneMirrorActive = _phoneMirrorActive.asStateFlow()

    private val _useFrontCamera = MutableStateFlow(false)
    val useFrontCamera = _useFrontCamera.asStateFlow()

    private val _torchEnabled = MutableStateFlow(false)
    val torchEnabled = _torchEnabled.asStateFlow()

    private val _linearZoom = MutableStateFlow(0f)
    val linearZoom = _linearZoom.asStateFlow()

    private val _camResHeight = MutableStateFlow(1080)
    val camResHeight = _camResHeight.asStateFlow()

    private val _camFps = MutableStateFlow(30)
    val camFps = _camFps.asStateFlow()

    @Volatile
    internal var activeService: OneControllService? = null
    @Volatile
    internal var pendingPreviewProvider: Preview.SurfaceProvider? = null

    fun clientOrNull(): OneControllClient? = _client

    fun client(context: Context): OneControllClient {
        val appCtx = context.applicationContext
        return _client ?: synchronized(this) {
            _client ?: OneControllClient(appCtx).also { c ->
                c.onNewAiApproval = { apr -> OneControllService.postAiApprovalNotification(appCtx, apr) }
                c.onAiPromptFinished = { pr -> OneControllService.postAiPromptResultNotification(appCtx, pr) }
                _client = c
            }
        }
    }

    fun mic(context: Context): PhoneMicStreamer {
        return _mic ?: synchronized(this) {
            _mic ?: PhoneMicStreamer(client(context), scope).also { _mic = it }
        }
    }

    fun screenMirror(context: Context): PhoneScreenStreamer {
        val appCtx = context.applicationContext
        return _screenMirror ?: synchronized(this) {
            _screenMirror ?: PhoneScreenStreamer(client(appCtx)) {
                _phoneMirrorActive.value = false
                activeService?.updateNotification()
            }.also { _screenMirror = it }
        }
    }

    fun startPhoneMirror(context: Context, resultCode: Int, data: Intent) {
        val appCtx = context.applicationContext
        _phoneMirrorActive.value = true
        val intent = Intent(appCtx, OneControllService::class.java).apply {
            action = OneControllService.ACTION_START_PHONE_MIRROR
            putExtra(OneControllService.EXTRA_RESULT_CODE, resultCode)
            putExtra(OneControllService.EXTRA_PROJECTION_DATA, data)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ContextCompat.startForegroundService(appCtx, intent)
        } else {
            appCtx.startService(intent)
        }
    }

    fun stopPhoneMirror(context: Context) {
        _phoneMirrorActive.value = false
        screenMirror(context).stop()
        activeService?.updateNotification()
    }

    fun ensureForegroundService(context: Context) {
        val intent = Intent(context.applicationContext, OneControllService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ContextCompat.startForegroundService(context.applicationContext, intent)
        } else {
            context.applicationContext.startService(intent)
        }
    }

    fun startCamera(context: Context) {
        _cameraActive.value = true
        client(context).setPhoneCamera(true)
        ensureForegroundService(context)
        activeService?.rebindCamera()
    }

    fun stopCamera(context: Context) {
        _cameraActive.value = false
        _torchEnabled.value = false
        CameraFrameEncoder.resetFps()
        client(context).setPhoneCamera(false)
        activeService?.unbindCamera()
        activeService?.updateNotification()
    }

    fun setFrontCamera(front: Boolean) {
        _useFrontCamera.value = front
        if (front) _torchEnabled.value = false
        if (_cameraActive.value) activeService?.rebindCamera()
    }

    fun setCamResolution(height: Int) {
        _camResHeight.value = height
        if (_cameraActive.value) activeService?.rebindCamera()
    }

    fun setCamFps(fps: Int) {
        _camFps.value = fps
        // Rebind Camera2 sensor target FPS range (e.g. 30 vs 60 FPS)
        if (_cameraActive.value) activeService?.rebindCamera()
    }

    fun setZoom(zoom: Float) {
        _linearZoom.value = zoom
        activeService?.applyZoom(zoom)
    }

    fun setTorch(enabled: Boolean) {
        _torchEnabled.value = enabled
        activeService?.applyTorch(enabled)
    }

    fun attachPreview(provider: Preview.SurfaceProvider?) {
        pendingPreviewProvider = provider
        if (_cameraActive.value) {
            activeService?.rebindCamera()
        }
    }

    fun startMic(context: Context) {
        ensureForegroundService(context)
        mic(context).start()
        activeService?.updateNotification()
    }

    fun stopMic(context: Context) {
        mic(context).stop()
        activeService?.updateNotification()
    }

    fun disconnectAll(context: Context) {
        stopCamera(context)
        stopMic(context)
        stopPhoneMirror(context)
        client(context).disconnect()
        context.applicationContext.stopService(Intent(context.applicationContext, OneControllService::class.java))
    }
}

class OneControllService : LifecycleService() {
    companion object {
        private const val CHANNEL_ID = "onecontroll_active"
        private const val AI_CHANNEL_ID = "onecontroll_ai_approvals"
        private const val NOTIF_ID = 1001
        const val ACTION_AI_APPROVAL_DECISION = "dev.onecontroll.phone.AI_APPROVAL_DECISION"
        const val ACTION_START_PHONE_MIRROR = "dev.onecontroll.phone.START_PHONE_MIRROR"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_PROJECTION_DATA = "projection_data"
        private const val EXTRA_APPROVAL_ID = "approval_id"
        private const val EXTRA_DECISION = "decision"
        private const val EXTRA_NOTIF_ID = "notif_id"
        private const val KEY_CUSTOM_REPLY = "ai_custom_reply"

        private fun ensureAiChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(NotificationManager::class.java)
                val ch = NotificationChannel(
                    AI_CHANNEL_ID,
                    "AI Approvals & Results",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Alerts when an AI coding tool needs input or finishes a command"
                    enableVibration(true)
                }
                nm.createNotificationChannel(ch)
            }
        }

        private fun hasNotifPermission(context: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
            } else {
                true
            }
        }

        fun postAiApprovalNotification(context: Context, apr: AiApprovalRequest) {
            if (!hasNotifPermission(context)) return
            ensureAiChannel(context)
            val notifId = (apr.id.hashCode() and 0x7FFFFFFF).coerceAtLeast(2000)

            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val openPi = PendingIntent.getActivity(
                context,
                notifId,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            fun decisionPi(decision: String, codeOffset: Int, mutable: Boolean = false): PendingIntent {
                val i = Intent(context, OneControllService::class.java).apply {
                    action = ACTION_AI_APPROVAL_DECISION
                    putExtra(EXTRA_APPROVAL_ID, apr.id)
                    putExtra(EXTRA_DECISION, decision)
                    putExtra(EXTRA_NOTIF_ID, notifId)
                }
                val mutFlag = if (mutable && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_MUTABLE
                } else {
                    PendingIntent.FLAG_IMMUTABLE
                }
                return PendingIntent.getService(
                    context,
                    notifId + codeOffset,
                    i,
                    PendingIntent.FLAG_UPDATE_CURRENT or mutFlag
                )
            }

            val remoteInput = RemoteInput.Builder(KEY_CUSTOM_REPLY)
                .setLabel("Custom instruction...")
                .build()
            val customAction = NotificationCompat.Action.Builder(
                android.R.drawable.ic_menu_send,
                "Custom",
                decisionPi("custom", 3, mutable = true)
            ).addRemoteInput(remoteInput).build()

            val body = apr.detail.ifBlank { "Tap Accept, Reject, or send a custom instruction." }
            val notif = NotificationCompat.Builder(context, AI_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle("${apr.tool}: ${apr.title}")
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setAutoCancel(true)
                .setContentIntent(openPi)
                .addAction(android.R.drawable.ic_input_add, "Accept", decisionPi("allow", 1))
                .addAction(android.R.drawable.ic_delete, "Reject", decisionPi("deny", 2))
                .addAction(customAction)
                .build()

            context.getSystemService(NotificationManager::class.java).notify(notifId, notif)
        }

        fun postAiPromptResultNotification(context: Context, pr: AiPromptResult) {
            if (!hasNotifPermission(context)) return
            ensureAiChannel(context)
            val notifId = (pr.id.hashCode() and 0x7FFFFFFF).coerceAtLeast(3000)
            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val openPi = PendingIntent.getActivity(
                context,
                notifId,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val title = if (pr.status == "error") "${pr.tool} error" else "${pr.tool} finished"
            val notif = NotificationCompat.Builder(context, AI_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_info_details)
                .setContentTitle(title)
                .setContentText(pr.summary)
                .setStyle(NotificationCompat.BigTextStyle().bigText(pr.summary))
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .setContentIntent(openPi)
                .build()
            context.getSystemService(NotificationManager::class.java).notify(notifId, notif)
        }
    }

    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private var cameraProvider: ProcessCameraProvider? = null
    private var boundCamera: Camera? = null

    override fun onCreate() {
        super.onCreate()
        OneControllSession.activeService = this
        createChannel()
        promoteForeground()
        if (OneControllSession.cameraActive.value) {
            rebindCamera()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_START_PHONE_MIRROR) {
            promoteForeground()
            val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, android.app.Activity.RESULT_CANCELED)
            @Suppress("DEPRECATION")
            val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(EXTRA_PROJECTION_DATA, Intent::class.java)
            } else {
                intent.getParcelableExtra(EXTRA_PROJECTION_DATA)
            }
            if (data != null) {
                val ok = OneControllSession.screenMirror(this).start(this, resultCode, data)
                if (!ok) {
                    OneControllSession.stopPhoneMirror(this)
                }
            } else {
                OneControllSession.stopPhoneMirror(this)
            }
            return START_STICKY
        }
        if (intent?.action == ACTION_AI_APPROVAL_DECISION) {
            val aprId = intent.getStringExtra(EXTRA_APPROVAL_ID)
            val decision = intent.getStringExtra(EXTRA_DECISION) ?: "allow"
            val notifId = intent.getIntExtra(EXTRA_NOTIF_ID, -1)
            val customReply = RemoteInput.getResultsFromIntent(intent)
                ?.getCharSequence(KEY_CUSTOM_REPLY)
                ?.toString()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            if (!aprId.isNullOrBlank()) {
                OneControllSession.client(this).respondAiApproval(aprId, decision, customReply)
            }
            if (notifId > 0) {
                getSystemService(NotificationManager::class.java).cancel(notifId)
            }
            return START_STICKY
        }
        promoteForeground()
        if (OneControllSession.cameraActive.value && boundCamera == null) {
            rebindCamera()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        unbindCamera()
        cameraExecutor.shutdown()
        if (OneControllSession.activeService == this) {
            OneControllSession.activeService = null
        }
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                "MightyControl Active Session",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps camera, microphone, and PC remote running in the background"
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val parts = mutableListOf<String>()
        if (OneControllSession.cameraActive.value) parts.add("Camera")
        if (OneControllSession.mic(this).active.value) parts.add("Mic")
        if (OneControllSession.client(this).streaming.value) parts.add("Screen")
        if (OneControllSession.phoneMirrorActive.value) parts.add("Cast")
        val status = if (parts.isEmpty()) "Connected to PC" else "Active: ${parts.joinToString(" · ")}"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("MightyControl running")
            .setContentText(status)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    fun updateNotification() {
        promoteForeground()
    }

    private fun promoteForeground() {
        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val hasCam = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                if (hasCam && OneControllSession.cameraActive.value) {
                    type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                }
                if (hasMic && OneControllSession.mic(this).active.value) {
                    type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                }
                if (OneControllSession.phoneMirrorActive.value) {
                    type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                }
            }
            runCatching { startForeground(NOTIF_ID, notif, type) }
                .onFailure { startForeground(NOTIF_ID, notif) }
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun rebindCamera() {
        val hasCam = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (!hasCam || !OneControllSession.cameraActive.value) return
        promoteForeground()

        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            cameraProvider = provider

            val resH = OneControllSession.camResHeight.value
            val targetFps = OneControllSession.camFps.value.coerceIn(15, 60)
            val targetSize = when (resH) {
                480 -> Size(640, 480)
                1080 -> Size(1920, 1080)
                else -> Size(1280, 720)
            }

            val client = OneControllSession.client(this)
            @Suppress("DEPRECATION")
            val analysisBuilder = ImageAnalysis.Builder()
                .setTargetResolution(targetSize)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)

            // Request hardware 30/60 FPS sensor output via Camera2Interop
            val fpsRange = if (targetFps >= 60) Range(60, 60) else Range(targetFps, targetFps)
            Camera2Interop.Extender(analysisBuilder)
                .setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)

            val analysis = analysisBuilder
                .build()
                .also { ia ->
                    ia.setAnalyzer(cameraExecutor) { image ->
                        val fps = OneControllSession.camFps.value
                        val quality = when {
                            OneControllSession.camResHeight.value >= 1080 && fps >= 60 -> 46
                            OneControllSession.camResHeight.value >= 1080 -> 54
                            else -> 60
                        }
                        CameraFrameEncoder.encodeAndSend(image, client, targetFps = fps, jpegQuality = quality)
                    }
                }

            val useFront = OneControllSession.useFrontCamera.value
            val selector = if (useFront) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
            val previewProvider = OneControllSession.pendingPreviewProvider

            runCatching {
                provider.unbindAll()
                val cam = if (previewProvider != null) {
                    val previewBuilder = Preview.Builder()
                    Camera2Interop.Extender(previewBuilder)
                        .setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
                    val preview = previewBuilder.build().also {
                        it.surfaceProvider = previewProvider
                    }
                    provider.bindToLifecycle(this, selector, preview, analysis)
                } else {
                    // Background-only headless camera streaming!
                    provider.bindToLifecycle(this, selector, analysis)
                }
                boundCamera = cam
                cam.cameraControl.setLinearZoom(OneControllSession.linearZoom.value)
                if (!useFront) {
                    cam.cameraControl.enableTorch(OneControllSession.torchEnabled.value)
                }
            }
        }, ContextCompat.getMainExecutor(this))
    }

    fun unbindCamera() {
        runCatching { cameraProvider?.unbindAll() }
        boundCamera = null
    }

    fun applyZoom(zoom: Float) {
        boundCamera?.cameraControl?.setLinearZoom(zoom)
    }

    fun applyTorch(enabled: Boolean) {
        if (!OneControllSession.useFrontCamera.value) {
            boundCamera?.cameraControl?.enableTorch(enabled)
        }
    }
}
